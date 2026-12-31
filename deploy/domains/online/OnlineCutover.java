import org.postgresql.util.PasswordUtil;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/**
 * Offline cutover of the circuit state and retrieval admission windows.
 * No remote SQL extension or multi-database transaction is required.
 * Stop clients first. Only the source or the target may accept writes.
 */
public final class OnlineCutover {
    private static final List<String> DOMAINS = List.of("model", "runtime", "knowledge", "tool");
    private static final String FROZEN = "cutover_online_frozen";
    private static final String SOURCE_TABLES = "model.cw_breaker,knowledge.cw_library_charge";
    private static final String TARGET_TABLES = "online.cw_breaker,online.cw_library_charge";
    private final String source;
    private final String target;
    private final String url;

    OnlineCutover(String db, int port) {
        require(db.matches("cw_[a-z0-9_]{1,36}") && !db.endsWith("_online")
                && port > 0 && port <= 65535, "Invalid management database");
        source = db;
        target = source + "_online";
        url = "jdbc:postgresql://127.0.0.1:" + port + "/";
    }

    public static void main(String[] args) {
        try {
            new OnlineCutover(args[1], Integer.parseInt(args[2])).run(args[0], Integer.parseInt(args[3]));
        } catch (SQLException problem) {
            System.err.println("Online operation failed. SQLSTATE=" + problem.getSQLState()
                    + " at " + Arrays.stream(problem.getStackTrace())
                    .filter(frame -> frame.getClassName().startsWith("OnlineCutover")
                            || frame.getClassName().equals("RestoreEvents"))
                    .map(StackTraceElement::getMethodName).distinct().toList());
            System.exit(1);
        } catch (IllegalStateException problem) {
            System.err.println(problem.getMessage());
            System.exit(1);
        } catch (Exception problem) {
            System.err.println("Online operation failed. Check private configuration: "
                    + problem.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static String scalar(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet row = st.executeQuery(sql)) {
            require(row.next(), "Missing result");
            String value = row.getString(1);
            require(!row.next(), "Unexpected multiple results");
            return value;
        }
    }

    private static boolean yes(Connection c, String sql) throws SQLException {
        return "t".equals(scalar(c, "select " + sql));
    }

    private Connection admin(String name) throws SQLException {
        var c = DriverManager.getConnection(url + name, System.getenv("CW_DB_USER"), System.getenv("CW_DB_PASSWORD"));
        exec(c, "set search_path=pg_catalog; set lock_timeout='5s'; set time zone 'UTC'");
        return c;
    }

    private String role(String d) { return target + "_" + d; }

    private static String secret(String d) {
        return System.getenv("CW_ONLINE_" + d.toUpperCase(Locale.ROOT) + "_PASSWORD");
    }

    private void run(String action, int batchSize) throws Exception {
        try (Connection primary = admin(source)) {
            require(yes(primary, "pg_try_advisory_lock(hashtext(current_database()),89)"),
                    "Another domain cutover is running");
            require(yes(primary, "obj_description('model'::regnamespace,'pg_namespace')="
                    + "'CloudWeave V42 domain cutover v1' and "
                    + "(select max(version::int) from public.flyway_schema_history where success)=42"),
                    "Apply the seven-domain V42 baseline first");
            boolean existing = yes(primary, "exists(select from pg_database where datname='" + target + "')");
            if (!action.equals("verify")) stopped(primary);
            if (!existing) {
                require(action.equals("activate") && !frozen(primary), "Missing Online database");
                exec(primary, "create database " + target + " template template0 encoding 'UTF8'");
            }
            try (Connection online = admin(target)) {
                if (!existing) create(online);
                require(yes(online, "source_db='" + source + "' from online.cw_online_owner"), "Wrong Online pair");
                validateLogins();
                switch (action) {
                    case "activate" -> activate(primary, online);
                    case "rollback" -> rollback(primary, online);
                    case "restore-events" -> {
                        String state = phase(online);
                        if (state.equals("RETURNED") || (state.equals("RETURNING") && !frozen(primary))) {
                            RestoreEvents.requireComplete(primary);
                            System.out.println("PASS no archived events remain. Verify rollback before restart");
                            return;
                        }
                        beginReturn(primary, online, state, true);
                        RestoreEvents.fence(primary);
                        commit(primary);
                        RestoreEvents.restore(primary, online, batchSize);
                        return;
                    }
                    case "verify" -> { }
                    default -> throw new IllegalArgumentException("Unknown command");
                }
                verify(primary, online);
            }
        }
    }

    private void stopped(Connection c) throws SQLException {
        require(yes(c, "not exists(select from pg_stat_activity where datname in ('" + source + "','" + target
                + "') and pid<>pg_backend_pid() and backend_type='client backend')"),
                "Stop both databases' clients before handoff");
    }

    private void create(Connection db) throws Exception {
        db.setAutoCommit(false);
        exec(db, "revoke all on database " + target + " from public");
        exec(db, Files.readString(Path.of("online.sql")));
        exec(db, "insert into online.cw_online_owner(source_db,phase) values('" + source + "','PREPARED')");
        for (String domain : DOMAINS) {
            String user = role(domain);
            String hash = PasswordUtil.encodeScramSha256(secret(domain).toCharArray());
            exec(db, "create role " + user + " login nosuperuser nocreatedb nocreaterole noinherit"
                    + " noreplication nobypassrls password '" + hash + "'");
            exec(db, "grant connect on database " + target + " to " + user);
            exec(db, "alter role " + user + " in database " + target
                    + " set search_path to pg_catalog,online,pg_temp");
            exec(db, "grant usage on schema online to " + user);
            exec(db, "grant select on online.cw_online_owner to " + user);
        }
        db.commit();
        db.setAutoCommit(true);
    }

    private void grants(Connection c, boolean on) throws SQLException {
        String action = on ? "grant " : "revoke ";
        String preposition = on ? " to " : " from ";
        for (String d : DOMAINS) {
            String suffix = preposition + role(d);
            exec(c, action + "select, insert, update on online.cw_breaker" + suffix);
            if (d.equals("runtime")) {
                exec(c, action + "select, insert, delete on online.cw_event_body, online.cw_release_snapshot" + suffix);
            }
            if (d.equals("knowledge")) {
                exec(c, action + "select, insert, delete, update(id) on online.cw_library_charge" + suffix);
            }
        }
    }

    private void validateLogins() throws SQLException {
        for (String d : DOMAINS) {
            try (Connection c = DriverManager.getConnection(url + target, role(d), secret(d))) {
                require(yes(c, "current_user=current_database()||'_" + d + "' and current_user=session_user"
                        + " and not (rolsuper or rolcreatedb or rolcreaterole or rolbypassrls)"
                        + " and not has_schema_privilege('online','CREATE')"
                        + " and not has_table_privilege('online.cw_online_owner','UPDATE')"
                        + " and 'cw_breaker'::regclass='online.cw_breaker'::regclass"
                        + " and (select source_db='" + source + "' from online.cw_online_owner)"
                        + " from pg_roles where rolname=current_user"), "Unexpected Online login or privileges");
            }
        }
    }

    private static String phase(Connection db) throws SQLException {
        return scalar(db, "select phase from online.cw_online_owner");
    }

    private static boolean frozen(Connection db) throws SQLException {
        int count = Integer.parseInt(scalar(db, """
            select count(*) from pg_trigger
              where tgname='cutover_online_frozen' and tgenabled='O' and tgtype=62
                and tgfoid=to_regprocedure('cw_online_guard.reject_write()')
                and tgrelid in ('model.cw_breaker'::regclass,'knowledge.cw_library_charge'::regclass)
            """));
        boolean marker = yes(db, "to_regnamespace('cw_online_guard') is not null");
        require(marker ? count == 2 : count == 0, "Unexpected management write fence");
        return marker;
    }

    private static void lock(Connection db, String tables) throws SQLException {
        db.setAutoCommit(false);
        exec(db, "lock table " + tables + " in access exclusive mode");
    }

    private static void commit(Connection db) throws SQLException {
        db.commit();
        db.setAutoCommit(true);
    }

    private static void unfreeze(Connection db) throws SQLException {
        exec(db, "drop trigger if exists cutover_online_archive on runtime.cw_event");
        exec(db, "drop function if exists cw_online_guard.reject_archive()");
        exec(db, "drop trigger if exists cutover_online_erase on runtime.cw_event");
        exec(db, "drop index if exists runtime.cutover_online_pending");
        exec(db, "drop function if exists cw_online_guard.archive_event(uuid,integer,jsonb)");
        exec(db, "drop function if exists cw_online_guard.enqueue_erasure()");
        exec(db, "drop table if exists cw_online_guard.cw_event_erasure");
        for (String name : SOURCE_TABLES.split(",")) exec(db, "drop trigger " + FROZEN + " on " + name);
        exec(db, "drop function cw_online_guard.reject_write()");
        exec(db, "drop schema cw_online_guard restrict");
    }

    private void activate(Connection primary, Connection online) throws Exception {
        String current = phase(online);
        require(!current.equals("RETURNING"), "Finish the interrupted rollback first");
        boolean fenced = frozen(primary);
        require(!current.equals("ACTIVE") || fenced, "Missing management write fence");
        if (!fenced || !yes(primary, "to_regclass('runtime.cutover_online_pending') is not null and "
                + "to_regclass('cw_online_guard.cw_event_erasure') is not null and "
                + "to_regprocedure('cw_online_guard.archive_event(uuid,integer,jsonb)') is not null")) {
            lock(primary, SOURCE_TABLES + ",runtime.cw_event");
            exec(primary, Files.readString(Path.of("freeze.sql")));
            exec(primary, "grant usage on schema cw_online_guard to " + source + "_runtime");
            exec(primary, "grant execute on function cw_online_guard.archive_event(uuid,integer,jsonb) to " + source + "_runtime");
            exec(primary, "grant select,delete on cw_online_guard.cw_event_erasure to " + source + "_runtime");
            commit(primary);
        }
        require(frozen(primary), "Management write fence not active");
        if (current.equals("ACTIVE")) return;
        // Durable fence first. A failed copy leaves zero writers; repeating activate can resume it.
        lock(primary, SOURCE_TABLES);
        lock(online, TARGET_TABLES);
        copyAndCompare(primary, online, true);
        grants(online, true);
        exec(online, "update online.cw_online_owner set phase='ACTIVE'");
        commit(online);
        commit(primary);
    }

    private void beginReturn(Connection primary, Connection online, String current, boolean restore) throws SQLException {
        require(Set.of("ACTIVE", "RETURNING").contains(current) && frozen(primary),
                "Expected a frozen source and an active or returning Online store");
        lock(primary, "runtime.cw_event");
        if (!restore) RestoreEvents.requireComplete(primary);
        if (current.equals("ACTIVE")) {
            lock(online, TARGET_TABLES + ",online.cw_event_body,online.cw_release_snapshot");
            grants(online, false);
            exec(online, "update online.cw_online_owner set phase='RETURNING'");
            commit(online);
        }
    }

    private void rollback(Connection primary, Connection online) throws SQLException {
        String current = phase(online);
        if (current.equals("ACTIVE") || (current.equals("RETURNING") && frozen(primary)))
            beginReturn(primary, online, current, false);
        else RestoreEvents.requireComplete(primary);
        if (frozen(primary)) {
            lock(primary, SOURCE_TABLES);
            unfreeze(primary);
            // A PREPARED/RETURNED owner never accepted new writes during a failed activation.
            if (phase(online).equals("RETURNING")) {
                lock(online, TARGET_TABLES);
                copyAndCompare(online, primary, false);
                // No primary pointer remains. Retiring the outbox must never leave private derived copies behind.
                exec(online, "truncate online.cw_event_body,online.cw_release_snapshot");
                commit(online);
            }
            commit(primary);
        }
        // Replaying after the primary commit must never overwrite later management writes.
        exec(online, "update online.cw_online_owner set phase='RETURNED' where phase<>'RETURNED'");
    }

    private record Relation(String original, String online, String columns, String order, boolean identity) {}
    private static final List<Relation> TABLES = List.of(
            new Relation("model.cw_breaker", "online.cw_breaker",
                    "project,policy_ref,provider,model,failures,generation,open_until,probing",
                    "project collate \"C\",policy_ref collate \"C\",provider collate \"C\",model collate \"C\"", false),
            new Relation("knowledge.cw_library_charge", "online.cw_library_charge",
                    "id,project,kb,searched,tokens,charged_at", "id", true));

    private static void copyAndCompare(Connection from, Connection to, boolean forward) throws SQLException {
        for (Relation spec : TABLES) {
            String input = forward ? spec.original() : spec.online();
            String output = forward ? spec.online() : spec.original();
            int width = spec.columns().split(",").length;
            String placeholders = String.join(",", Collections.nCopies(width, "?"));
            String insert = "insert into " + output + "(" + spec.columns() + ") "
                    + (spec.identity() ? "overriding system value " : "") + "values (" + placeholders + ")";
            String query = "select " + spec.columns() + " from " + input;
            exec(to, "truncate table " + output);
            int count = 0;
            try (PreparedStatement q = from.prepareStatement(query);
                 PreparedStatement add = to.prepareStatement(insert)) {
                q.setFetchSize(512);
                try (ResultSet rows = q.executeQuery()) {
                    while (rows.next()) {
                        for (int i = 1; i <= width; i++) add.setObject(i, rows.getObject(i));
                        add.addBatch();
                        if (++count % 512 == 0) add.executeBatch();
                    }
                    if (count % 512 != 0) add.executeBatch();
                }
            }
            if (spec.identity()) {
                long next = Math.max(nextValue(from, input), nextValue(to, output));
                exec(to, "alter table " + output + " alter column id restart with " + next);
                require(nextValue(to, output) == next, "Charge sequence mismatch");
            }
            compare(from, to, input, output, spec);
            System.out.println("PASS matched " + input + " -> " + output + " rows=" + count);
        }
    }

    private static long nextValue(Connection c, String relation) throws SQLException {
        String sequence = scalar(c, "select pg_get_serial_sequence('" + relation + "','id')");
        require(sequence != null && sequence.matches("(online|knowledge)[.]cw_library_charge_id_seq"),
                "Unexpected charge sequence");
        return Long.parseLong(scalar(c, "select greatest((select coalesce(max(id),0)+1 from " + relation
                + "), last_value + is_called::int) from " + sequence));
    }

    private static void compare(Connection from, Connection to, String input, String output, Relation spec)
            throws SQLException {
        String query = "select jsonb_build_array(" + spec.columns() + ")::text from %s order by " + spec.order();
        try (Statement a = from.createStatement(); Statement b = to.createStatement()) {
            a.setFetchSize(512);
            b.setFetchSize(512);
            try (ResultSet left = a.executeQuery(query.formatted(input));
                 ResultSet right = b.executeQuery(query.formatted(output))) {
                while (left.next()) require(right.next() && left.getString(1).equals(right.getString(1)),
                        "Cutover content mismatch");
                require(!right.next(), "Cutover row count mismatch");
            }
        }
    }

    private void verify(Connection primary, Connection online) throws SQLException {
        String state = phase(online);
        boolean active = state.equals("ACTIVE");
        require((active || state.equals("RETURNED")) && active == frozen(primary),
                "Incomplete handoff. Re-run the uncompleted command before starting clients");
        if (active) {
            require(yes(primary, "exists(select from pg_index where indexrelid='runtime.cutover_online_pending'::regclass"
                    + " and indrelid='runtime.cw_event'::regclass and indisvalid and indpred is not null)"),
                    "Missing pending event index");
            require(yes(primary, "exists(select from pg_trigger where tgname='cutover_online_erase'"
                    + " and tgrelid='runtime.cw_event'::regclass and tgenabled='O'"
                    + " and tgfoid=to_regprocedure('cw_online_guard.enqueue_erasure()'))"),
                    "Missing event erasure outbox");
            for (String domain : List.of("iam","studio","model","runtime","knowledge","tool","evaluation")) {
                require(yes(primary, "has_function_privilege('" + source + "_" + domain
                                + "','cw_online_guard.archive_event(uuid,integer,jsonb)','EXECUTE')")
                                == domain.equals("runtime"), "Unexpected archive procedure grant");
                for (String operation : List.of("SELECT","INSERT","DELETE","UPDATE","TRUNCATE"))
                    require(yes(primary, "has_table_privilege('" + source + "_" + domain
                                    + "','cw_online_guard.cw_event_erasure','" + operation + "')")
                                    == (domain.equals("runtime") && Set.of("SELECT","DELETE").contains(operation)),
                            "Unexpected erasure outbox grant");
            }
        } else {
            require(yes(online, "not exists(select from online.cw_event_body)"
                    + " and not exists(select from online.cw_release_snapshot)"),
                    "Unexpected derived data after rollback");
        }
        for (String domain : DOMAINS) {
            String user = role(domain);
            for (String operation : List.of("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE")) {
                privilege(online, user, "cw_breaker", operation, active && Set.of("SELECT", "INSERT", "UPDATE").contains(operation));
                for (String relation : List.of("cw_event_body", "cw_release_snapshot")) {
                    privilege(online, user, relation, operation, active && domain.equals("runtime")
                            && Set.of("SELECT", "INSERT", "DELETE").contains(operation));
                }
                privilege(online, user, "cw_library_charge", operation, active && domain.equals("knowledge")
                        && Set.of("SELECT", "INSERT", "DELETE").contains(operation));
            }
            require(yes(online, "has_column_privilege('" + user + "','online.cw_library_charge','id','UPDATE')")
                    == (active && domain.equals("knowledge")), "Knowledge purge lock grant mismatch");
        }
        System.out.println("PASS handoff state=" + state + " roles=4 sourceFrozen=" + active
                + " source=" + source + " target=" + target);
    }

    private static void privilege(Connection db, String user, String relation, String operation, boolean expected)
            throws SQLException {
        require(yes(db, "has_table_privilege('" + user + "','online." + relation + "','" + operation + "')")
                == expected, "Unexpected grant on " + relation + " " + operation);
    }
}
