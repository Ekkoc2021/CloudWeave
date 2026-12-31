import org.flywaydb.core.Flyway;
import org.postgresql.util.PasswordUtil;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.regex.*;

/** Local, offline-only V42 handoff. All schema, role and data changes commit together. */
public class Cutover {
    static final List<String> DOMAINS = List.of("iam", "studio", "model", "runtime", "knowledge", "tool", "evaluation");
    static final Map<String, String> KINDS = Map.of(
            "model", "'MODEL','POLICY'", "studio", "'SKILL','WORKFLOW','LAUNCH','TEMPLATE'",
            "runtime", "'MEMORY','GUARD','QUOTA'", "knowledge", "'RETRIEVAL'");
    static final List<String> REGISTRY = List.of("cw_resource", "cw_resource_version");
    static final Pattern PERMISSION = Pattern.compile("([SIUD])(\\([a-z_,]+\\))?");
    static final Map<String, String> RIGHTS = Map.of("S","SELECT","I","INSERT","U","UPDATE","D","DELETE");
    static final String ALL = String.join(",", DOMAINS);
    static final String SCHEMAS = "'" + ALL.replace(",", "','") + "'";
    static final String MARK = "CloudWeave V42 domain cutover v1";
    static final Map<String, String> HOMES = new TreeMap<>();
    static final Map<String, Map<String, String>> MATRIX = new TreeMap<>();
    static String db;
    static String host;
    static Connection conn;

    static String env(String key) { return Objects.requireNonNull(System.getenv(key), key); }
    static String role(String domain) { return db + "_" + domain; }
    static String password(String domain) { return env("CW_" + domain.toUpperCase(Locale.ROOT) + "_DB_PASSWORD"); }
    static Connection open(String database) throws SQLException {
        return DriverManager.getConnection(host + database, env("CW_DB_USER"), env("CW_DB_PASSWORD"));
    }
    static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    static void exec(String sql) throws SQLException {
        try (Statement s = conn.createStatement()) { s.execute(sql); }
    }
    static List<String> list(String sql) throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) result.add(rs.getString(1));
        }
        return result;
    }
    static String scalar(String sql) throws SQLException {
        List<String> values = list(sql);
        require(values.size() == 1, "Expected one result for " + sql);
        return values.getFirst();
    }
    static void readMatrix() throws Exception {
        var lines = Files.readAllLines(Path.of("access.tsv"));
        var header = lines.removeFirst().split("\t");
        require(Arrays.asList(header).subList(2, 9).equals(DOMAINS), "Review access matrix headers");
        for (var line : lines) {
            String[] fields = line.split("\t");
            require(fields.length == 10 && fields[0].matches("cw_[a-z_]+")
                    && DOMAINS.contains(fields[1]), "Unexpected access row: " + fields[0]);
            HOMES.put(fields[0], fields[1]);
            var grants = new TreeMap<String, String>();
            for (int i = 0; i < DOMAINS.size(); i++) grants.put(DOMAINS.get(i), fields[i + 2]);
            MATRIX.put(fields[0], grants);
        }
    }
    static Flyway flyway() {
        Path migration = Path.of("../../../server/src/main/resources/db/migration").toAbsolutePath().normalize();
        return Flyway.configure().dataSource(host + db, env("CW_DB_USER"), env("CW_DB_PASSWORD"))
                .locations("filesystem:" + migration).target("42").cleanDisabled(true).load();
    }
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        db = args[1];
        int port = Integer.parseInt(args[2]);
        require(db.matches("cw_[a-z0-9_]{1,36}") && port > 0 && port <= 65535, "Invalid target");
        host = "jdbc:postgresql://127.0.0.1:" + port + "/";
        readMatrix();
        boolean rehearsal = mode.equals("rehearse");
        if (rehearsal) {
            require(db.startsWith("cw_schema_"), "Use a fresh cw_schema_ rehearsal database");
            mode = "bootstrap";
        }
        if (mode.equals("bootstrap")) {
            try (Connection admin = open("postgres")) {
                conn = admin;
                exec("CREATE DATABASE " + db + " TEMPLATE template0 ENCODING 'UTF8'");
            }
            flyway().migrate();
        }
        if (mode.equals("audit")) {
            try (Connection target = open(db)) {
                conn = target;
                audit();
                return;
            }
        }
        flyway().validate();
        try (Connection target = open(db)) {
            conn = target;
            require(scalar("select current_database()").equals(db), "Wrong database");
            require(scalar("select max(version::int) from public.flyway_schema_history where success").equals("42"),
                    "Only Flyway V42 is supported");
            if (mode.equals("refresh")) {
                conn.setAutoCommit(false);
                try {
                    exec("set local lock_timeout='5s'");
                    exec("select pg_advisory_xact_lock(hashtext(current_database()), 89)");
                    requireOnlineReturned();
                    checkMarker();
                    projections(false);
                    candidateGuard();
                    reviewGuard();
                    grants(true);
                    grants(false);
                    validateLayout();
                    conn.commit();
                } catch (Throwable failure) {
                    conn.rollback();
                    throw failure;
                } finally {
                    conn.setAutoCommit(true);
                }
            } else if (!mode.equals("verify")) {
                boolean reverse = mode.equals("rollback");
                require(reverse || mode.equals("bootstrap") || mode.equals("migrate"), "Unknown cutover mode");
                if (rehearsal) exec(Files.readString(Path.of("fixture.sql")));
                handoff(reverse);
                if (reverse) return;
            }
            verify();
            if (rehearsal) {
                conn = target;
                rehearse();
                audit();
                conn.setAutoCommit(true);
                conn.setReadOnly(false);
                handoff(true);
                require(scalar("select count(*) from public.cw_resource").equals("14"), "Rollback mismatch");
                System.out.println("PASS rehearsal and reverse handoff");
            }
        }
    }

    // V4 heads and versions are the only tables rebuilt. Do not discard custom
    // triggers, policy rules, ACLs or annotations from a non-standard installation.
    static void checkRegistrySource() throws SQLException {
        String pair = "('public.cw_resource'::regclass,'public.cw_resource_version'::regclass)";
        require(list("select relname from pg_class where oid in " + pair
                + " and (relkind<>'r' or relrowsecurity or relacl is not null or obj_description(oid,'pg_class') is not null)")
                .isEmpty(), "Custom registry layout or grants require manual reconciliation");
        require(list("select attname from pg_attribute where attrelid in " + pair
                + " and (attacl is not null or col_description(attrelid,attnum) is not null)")
                .isEmpty(), "Custom registry columns require manual reconciliation");
        require(list("select tgname from pg_trigger where tgrelid in " + pair
                + " and not tgisinternal and tgenabled='O'").equals(List.of("cw_cache_resource")),
                "Unexpected triggers on registry");
        require(scalar("select count(*) from pg_trigger where tgrelid in " + pair
                + " and not tgisinternal").equals("1"), "Disabled registry trigger detected");
        require(scalar("select count(*) from pg_constraint where conrelid in " + pair
                + " and contype='f'").equals("1"), "Custom registry FK requires a separate migration");
        require(list("select s from (select distinct kind s from public.cw_resource) k where s not in ("
                + String.join(",", KINDS.values()) + ")").isEmpty(), "Unknown registry kinds");
    }
    // Use the same advisory lock as OnlineCutover. The layout is part of its rollback contract.
    static void requireOnlineReturned() throws SQLException {
        require("t".equals(scalar("select to_regnamespace('cw_online_guard') is null")),
                "Complete the Online rollback before changing the domain layout");
    }

    static void handoff(boolean reverse) throws Exception {
        conn.setAutoCommit(false);
        try {
            exec("set local lock_timeout='5s'");
            exec("set local search_path=pg_catalog,public,pg_temp");
            exec("select pg_advisory_xact_lock(hashtext(current_database()), 89)");
            requireOnlineReturned();
            require(list("select pid from pg_stat_activity where datname=current_database() and pid<>pg_backend_pid()"
                    + " and backend_type='client backend'").isEmpty(), "Stop applications; migrate an offline copy");
            if (reverse) checkMarker();
            else {
                var found = list("select relname from pg_class where relnamespace='public'::regnamespace"
                        + " and relkind in ('r','p') and starts_with(relname,'cw_')");
                require(new TreeSet<>(found).equals(HOMES.keySet()), "Table inventory does not match V42: " + found);
                require(list("select nspname from pg_namespace where nspname in (" + SCHEMAS + ")").isEmpty(),
                        "Domain schemas already exist; check target and run verify");
            }
            for (String table : HOMES.keySet())
                exec("lock table " + qualified(table, reverse) + " in access exclusive mode");
            if (!reverse) checkRegistrySource();
            var before = fingerprint(reverse);
            if (reverse) {
                removeAccess();
                registry(true);
                moveTables(true);
                moveFunctions(true);
                retire();
            } else {
                provision();
                moveTables(false);
                moveFunctions(false);
                registry(false);
                access();
                validateLayout();
            }
            var after = fingerprint(!reverse);
            require(before.equals(after), "Content or sequence mismatch. Cutover cancelled.");
            conn.commit();
            System.out.println("COMMIT " + db + " direction=" + (reverse ? "public" : "domains")
                    + " unchanged=" + before.size() + " relations/sequences");
        } catch (Throwable failure) {
            conn.rollback();
            throw failure;
        } finally {
            conn.setAutoCommit(true);
        }
    }
    static String qualified(String table, boolean scoped) {
        return (scoped ? HOMES.get(table) : "public") + "." + table;
    }
    static Map<String, String> fingerprint(boolean scoped) throws Exception {
        Map<String, String> values = new TreeMap<>();
        long count = 0;
        for (String table : HOMES.keySet()) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            try (Statement s = conn.createStatement()) {
                s.setFetchSize(256);
                try (ResultSet rs = s.executeQuery("select sha256(convert_to(to_jsonb(t)::text,'UTF8')) from "
                        + qualified(table, scoped) + " t order by 1")) {
                    while (rs.next()) { hash.update(rs.getBytes(1)); count++; }
                }
            }
            values.put(table, HexFormat.of().formatHex(hash.digest()));
        }
        for (var seq : sequences(scoped)) {
            String[] pair = seq.split(":");
            String owner = scoped ? HOMES.get(pair[0]) : "public";
            values.put(pair[1], scalar("select last_value || ':' || is_called from " + owner + "." + pair[1]));
        }
        System.out.println("Verified snapshot tables=" + HOMES.size() + " rows=" + count
                + " sequences=" + (values.size() - HOMES.size()));
        return values;
    }
    static List<String> sequences(boolean scoped) throws SQLException {
        return list("""
            select t.relname || ':' || s.relname from pg_depend d
            join pg_class s on d.objid=s.oid and d.classid='pg_class'::regclass
            join pg_class t on d.refobjid=t.oid and d.refclassid='pg_class'::regclass
            join pg_namespace n on t.relnamespace=n.oid
            where s.relkind='S' and t.relnamespace=s.relnamespace and d.deptype in ('i','a')
            and starts_with(t.relname,'cw_') and n.nspname in (
            """ + (scoped ? SCHEMAS : "'public'") + ")");
    }

    static String path(String first) {
        return "pg_catalog," + first + "," + String.join(",", DOMAINS.stream().filter(d -> !d.equals(first)).toList())
                + ",public,pg_temp";
    }
    static void provision() throws Exception {
        Set<String> passwords = new HashSet<>();
        for (String d : DOMAINS) {
            String user = role(d);
            String secret = password(d);
            require(secret.matches("[A-Za-z0-9_-]{32,128}") && passwords.add(secret), "Invalid credentials");
            String encoded = PasswordUtil.encodeScramSha256(secret.toCharArray());
            exec("create role " + user + " login nosuperuser nocreatedb nocreaterole noinherit noreplication"
                    + " nobypassrls password '" + encoded + "'");
            exec("create schema " + d);
            exec("comment on schema " + d + " is '" + MARK + "'");
            exec("grant connect on database " + db + " to " + user);
            exec("alter role " + user + " in database " + db + " set search_path to " + path(d));
        }
        for (String d : DOMAINS) exec("grant usage on schema " + ALL + ", public to " + role(d));
    }
    static void checkMarker() throws SQLException {
        require(scalar("select count(*) from pg_namespace where nspname in (" + SCHEMAS
                + ") and obj_description(oid, 'pg_namespace')='" + MARK + "'").equals("7"), "No V42 marker");
    }
    static void retire() throws SQLException {
        for (String d : DOMAINS) {
            String user = role(d);
            exec("revoke usage on schema " + ALL + ", public from " + user);
            exec("revoke connect on database " + db + " from " + user);
            exec("alter role " + user + " in database " + db + " reset search_path");
            exec("drop role " + user);
        }
        for (String d : DOMAINS) exec("drop schema " + d + " restrict");
    }
    static void moveTables(boolean reverse) throws SQLException {
        for (var t : HOMES.keySet()) if (!REGISTRY.contains(t))
            exec("alter table " + qualified(t, reverse) + " set schema " + (reverse ? "public" : HOMES.get(t)));
    }
    static final Map<String, String> ROUTINES = Map.of(
            "iam", "index_tool_task index_flow_task index_mcp_task",
            "model", "meter_delta track_admission track_tokens reset_seconds quota_window meter_snapshot"
                    + " meter_settle change_cost reserve_once settle_once",
            "runtime", "flow_visible flow_active drop_tool_results live_sources unpin_forgotten",
            "studio", "touch_cache",
            "tool", "dispatch_manual_clock",
            "knowledge", "drop_heat");
    static final Map<String, String> EXECUTE = Map.of(
            "live_sources", "studio,model,runtime,knowledge,tool,evaluation",
            "flow_visible", "studio,model,runtime,knowledge,tool,evaluation",
            "flow_active", "runtime,tool",
            "quota_window", "studio,model,runtime,knowledge,evaluation",
            "meter_delta", "studio,model,runtime,knowledge",
            "meter_snapshot", "model,runtime,knowledge",
            "meter_settle", "model,runtime,knowledge",
            "change_cost", "model,runtime,knowledge",
            "reserve_once", "model,runtime,knowledge",
            "settle_once", "model,runtime,knowledge");
    static void moveFunctions(boolean reverse) throws SQLException {
        for (var item : ROUTINES.entrySet()) for (String name : item.getValue().split(" ")) {
            String old = reverse ? item.getKey() : "public";
            String destination = reverse ? "public" : item.getKey();
            String args = scalar("select oidvectortypes(proargtypes) from pg_proc where proname='cw_" + name
                    + "' and pronamespace='" + old + "'::regnamespace and not prosecdef");
            String signature = "cw_" + name + "(" + args + ")";
            exec("alter function " + old + "." + signature + " set schema " + destination);
            String id = destination + "." + signature;
            if (reverse) {
                exec("alter function " + id + " reset search_path");
                exec("grant execute on function " + id + " to public");
            } else {
                exec("alter function " + id + " set search_path to " + path(destination));
                exec("revoke execute on function " + id + " from public");
            }
            if (EXECUTE.containsKey(name)) for (String d : EXECUTE.get(name).split(",")) {
                exec((reverse ? "revoke" : "grant") + " execute on function " + id
                        + (reverse ? " from " : " to ") + role(d));
            }
        }
    }
    static void registry(boolean reverse) throws SQLException {
        // Rebuild only V4's two tables. Their PKs already include the partition key.
        // Recreate V42's cache trigger AFTER copying: existing epochs must stay unchanged.
        String target = reverse ? "public" : "studio";
        for (String t : REGISTRY) {
            String source = qualified(t, reverse);
            String dest = qualified(t, !reverse);
            exec("create table " + dest + " (like " + source + " including all)"
                    + (reverse ? "" : " partition by list(kind)"));
            if (!reverse) for (var kind : KINDS.entrySet())
                exec("create table " + kind.getKey() + "." + t + "_" + kind.getKey()
                        + " partition of " + dest + " for values in (" + kind.getValue() + ")");
            exec("insert into " + dest + " select * from " + source);
        }
        exec("alter table " + target + ".cw_resource_version add foreign key(project,kind,resource_key)"
                + " references " + target + ".cw_resource");
        exec("create trigger cw_cache_resource after insert or update or delete on " + target
                + ".cw_resource for each row execute function " + (reverse ? "studio" : target) + ".cw_touch_cache()");
        for (String t : REGISTRY.reversed()) exec("drop table " + qualified(t, reverse) + " restrict");
    }
    static String sqlRights(String tokens) {
        Matcher m = PERMISSION.matcher(tokens);
        List<String> result = new ArrayList<>();
        int pos = 0;
        while (m.find()) {
            require(m.start() == pos, "Malformed rights " + tokens);
            result.add(RIGHTS.get(m.group(1)) + (m.group(2) == null ? "" : m.group(2)));
            pos = m.end();
        }
        require(pos == tokens.length() && pos > 0, "Malformed rights " + tokens);
        return String.join(",", result);
    }
    static void grants(boolean revoke) throws SQLException {
        String op = revoke ? "revoke " : "grant ";
        String dest = revoke ? " from " : " to ";
        for (String t : MATRIX.keySet()) for (String d : DOMAINS) {
            String spec = MATRIX.get(t).get(d);
            if (revoke || !spec.equals("-")) {
                String rights = revoke ? "select,insert,update,delete" : sqlRights(spec);
                exec(op + rights + " on " + qualified(t, true) + dest + role(d));
            }
        }
        // The identity sequence of an ALWAYS column never needs nextval permissions.
        for (String seq : sequences(true)) {
            String[] pair = seq.split(":");
            String table = pair[0], id = HOMES.get(table) + "." + pair[1];
            if (!scalar("select deptype from pg_depend where objid='" + id
                    + "'::regclass and classid='pg_class'::regclass and deptype in ('a','i')").equals("a")) continue;
            for (String d : DOMAINS) if (MATRIX.get(table).get(d).contains("I"))
                exec(op + "usage on sequence " + id + dest + role(d));
        }
    }


    // Non-IAM services can revalidate a ticket by id. Only the IAM provider needs
    // credential digests, password hashes or the actual MFA secret.
    static final Map<String,String> PROJECTIONS = Map.of(
            "cw_member", "project, member, version, scope_id, profile, valid_until",
            "cw_account", "username, display_name, enabled, super_admin, must_change, "
                    + "case when mfa_secret is null then null else 'configured' end as mfa_secret");
    static String visibleName(String table, String domain) {
        if (!domain.equals("iam") && PROJECTIONS.containsKey(table)) return domain + "." + table;
        return qualified(table, true);
    }
    static void projections(boolean remove) throws SQLException {
        for (String d : DOMAINS) {
            if (d.equals("iam")) continue;
            for (var e : PROJECTIONS.entrySet()) {
                String view = visibleName(e.getKey(), d);
                boolean exists = scalar("select to_regclass('" + view + "') is not null").equals("t");
                if (exists) require(MARK.equals(scalar("select obj_description('" + view
                        + "'::regclass,'pg_class')")), "Unexpected object " + view);
                if (remove) {
                    if (exists) exec("drop view " + view + " restrict");
                } else {
                    exec("create or replace view " + view + " with (security_barrier=true) as select "
                            + e.getValue() + " from iam." + e.getKey());
                    exec("comment on view " + view + " is '" + MARK + "'");
                    exec("grant select on " + view + " to " + role(d));
                }
            }
        }
    }
    static void candidateGuard() throws SQLException, IOException {
        String sql = Files.readString(Path.of("regression.sql")).replace("@evaluation@", role("evaluation"));
        exec(sql);
    }
    static void reviewGuard() throws SQLException, IOException {
        exec(Files.readString(Path.of("review.sql")).replace("@studio@", role("studio"))
                .replace("@runtime@", role("runtime")));
        exec("drop trigger if exists cutover_lock on evaluation.cw_eval_suite");
        lockOnly("cw_eval_suite", "id", "studio");
    }
    static void access() throws SQLException, IOException {
        candidateGuard();
        projections(false);
        grants(false);
        for (String t : REGISTRY) {
            String table = qualified(t, true);
            exec("alter table " + table + " enable row level security");
            exec("create policy read_registry on " + table + " for select using (true)");
            for (var e : KINDS.entrySet()) {
                String filter = "(kind in (" + e.getValue() + "))";
                exec("create policy write_" + e.getKey() + " on " + table + " to " + role(e.getKey())
                        + " using " + filter + " with check " + filter);
            }
        }
        for (String t : List.of("cw_inbox_task", "cw_cache_revision")) {
            String table = qualified(t, true);
            exec("alter table " + table + " enable row level security");
            String test = t.equals("cw_cache_revision") ? "(pg_trigger_depth()>0)"
                    : "(pg_trigger_depth()>0 or current_user='" + role("iam") + "')";
            if (t.equals("cw_cache_revision"))
                exec("create policy read_epoch on " + table + " for select using (true)");
            exec("create policy derived on " + table + " using " + test + " with check " + test);
        }
        // PostgreSQL SELECT FOR [KEY] SHARE/UPDATE requires UPDATE on one column.
        // The narrow grant satisfies the lock checker; a trigger forbids a write through it.
        exec("""
            create function studio.cutover_lock_only() returns trigger
            language plpgsql set search_path=pg_catalog as $$
            begin
                if current_user = any(tg_argv) then
                    raise exception 'lock-only grant' using errcode='42501';
                end if;
                return new;
            end $$""");
        exec("revoke execute on function studio.cutover_lock_only() from public");
        lockOnly("cw_agent", "project", "iam", "runtime", "tool", "evaluation");
        lockOnly("cw_run", "id", "tool");
        reviewGuard();
    }
    static void lockOnly(String table, String column, String... domains) throws SQLException {
        String args = String.join(",", Arrays.stream(domains).map(d -> "'" + role(d) + "'").toList());
        exec("create trigger cutover_lock before update of " + column + " on " + qualified(table, true)
                + " for each row execute function studio.cutover_lock_only(" + args + ")");
    }
    static void removeAccess() throws SQLException {
        exec("drop trigger if exists cutover_trip on studio.cw_rollout");
        exec("drop trigger if exists cutover_route on studio.cw_agent");
        exec("drop function if exists studio.cutover_trip_only()");
        exec("drop trigger if exists cutover_lock on evaluation.cw_eval_suite");
        exec("drop trigger if exists cutover_ticket_policy on tool.cw_invocation");
        exec("drop function if exists tool.cutover_invalidate_ticket()");
        exec("drop trigger if exists cutover_candidate_job on studio.cw_release");
        exec("drop trigger if exists cutover_candidate_draft on studio.cw_release");
        exec("drop function if exists studio.cutover_regression_candidate()");
        projections(true);
        for (String t : List.of("cw_inbox_task", "cw_cache_revision")) {
            String table = qualified(t, true);
            exec("drop policy derived on " + table);
            if (t.equals("cw_cache_revision")) exec("drop policy read_epoch on " + table);
            exec("alter table " + table + " disable row level security");
        }
        exec("drop trigger cutover_lock on studio.cw_agent");
        exec("drop trigger cutover_lock on runtime.cw_run");
        exec("drop function studio.cutover_lock_only()");
        grants(true);
    }

    static void validateRegistry() throws SQLException {
        for (String t : REGISTRY) for (var e : KINDS.entrySet()) {
            String id = e.getKey() + "." + t + "_" + e.getKey();
            String bounds = scalar("select pg_get_expr(c.relpartbound,c.oid) from pg_class c"
                    + " join pg_inherits i on i.inhrelid=c.oid where c.oid='" + id + "'::regclass"
                    + " and i.inhparent='studio." + t + "'::regclass");
            require(bounds.startsWith("FOR VALUES IN"), "Not a list partition " + id);
            var values = new TreeSet<String>();
            Pattern.compile("'[A-Z]+'").matcher(bounds).results().forEach(m -> values.add(m.group()));
            require(values.equals(new TreeSet<>(Arrays.asList(e.getValue().split(",")))), "Partition drift " + id);
        }
        var triggers = List.of("cw_cache_active", "cw_cache_resource", "cw_count_allowed", "cw_count_tokens",
                "cw_dispatch_manual_clock", "cw_flow_work", "cw_heat_erase", "cw_mcp_work", "cw_memory_forget",
                "cw_reset_requests", "cw_reset_usage", "cw_tool_erase", "cw_tool_work");
        var active = list("select t.tgname from pg_trigger t join pg_class c on c.oid=t.tgrelid "
                + "join pg_namespace n on n.oid=c.relnamespace where n.nspname in (" + SCHEMAS + ") "
                + "and t.tgparentid=0 and t.tgenabled='O' and not t.tgisinternal and starts_with(t.tgname,'cw_')");
        require(active.size() == triggers.size() && active.containsAll(triggers), "V42 trigger drift");
        require(scalar("select count(*) from pg_class where relrowsecurity and oid in "
                + "('studio.cw_resource'::regclass,'studio.cw_resource_version'::regclass,"
                + "'studio.cw_cache_revision'::regclass,'iam.cw_inbox_task'::regclass)").equals("4"),
                "RLS disabled on shared table");
        require(scalar("select count(*) from pg_proc p join pg_namespace n on n.oid=p.pronamespace"
                + " where n.nspname in (" + SCHEMAS + ") and starts_with(p.proname,'cw_')"
                + " and not p.prosecdef and p.proconfig::text like '%search_path=pg_catalog,%pg_temp%'")
                .equals("21"), "V42 function ownership or search_path drift");
        require(scalar("select count(*) from pg_trigger where tgenabled='O' "
                + "and tgfoid='studio.cutover_trip_only()'::regprocedure "
                + "and ((tgrelid='studio.cw_rollout'::regclass and tgname='cutover_trip') "
                + "or (tgrelid='studio.cw_agent'::regclass and tgname='cutover_route'))").equals("2"),
                "Missing canary fences");
        System.out.println("PASS 8 partitions, 13 V42 triggers, 21 routines, 4 RLS tables");
    }
    static void validateLayout() throws SQLException {
        checkMarker();
        validateRegistry();
        require(scalar("select count(*) from pg_trigger where tgenabled='O' and "
                + "((tgrelid='evaluation.cw_eval_suite'::regclass and tgname='cutover_lock'"
                + " and tgfoid='studio.cutover_lock_only()'::regprocedure)"
                + " or (tgrelid='tool.cw_invocation'::regclass and tgname='cutover_ticket_policy'"
                + " and tgfoid='tool.cutover_invalidate_ticket()'::regprocedure))").equals("2"),
                "Missing Studio approval or suite guard");
        require(scalar("select count(*) from pg_trigger where tgrelid='studio.cw_release'::regclass"
                + " and tgfoid='studio.cutover_regression_candidate()'::regprocedure and tgenabled='O'"
                + " and ((tgname='cutover_candidate_job' and tgdeferrable and tginitdeferred)"
                + " or (tgname='cutover_candidate_draft' and not tgdeferrable))").equals("2"),
                "Missing candidate guard");
        require(sequences(true).size() == 7, "Unexpected sequence count");
        for (String t : HOMES.keySet()) {
            require(scalar("select to_regclass('" + qualified(t, true)
                    + "') is not null and to_regclass('public." + t + "') is null").equals("t"), "Ambiguous table " + t);
        }
        require(scalar("select count(*) from pg_inherits where inhparent in"
                + " ('studio.cw_resource'::regclass,'studio.cw_resource_version'::regclass)").equals("8"),
                "Unexpected registry partitions");
        for (String d : DOMAINS) {
            String user = role(d);
            validateDetails(d);
            require(scalar("select not (rolsuper or rolcreatedb or rolcreaterole or rolreplication or rolbypassrls)"
                    + " and rolcanlogin from pg_roles where rolname='" + user + "'").equals("t"), "Role drift " + user);
            require(list("select nspname from pg_namespace where nspname in (" + SCHEMAS + ",'public')"
                    + " and has_schema_privilege('" + user + "',oid,'CREATE')").isEmpty(), "Unsafe CREATE for " + user);
            for (String t : HOMES.keySet()) {
                String tokens = MATRIX.get(t).get(d);
                var privileges = list("select p from unnest(array['SELECT','INSERT','UPDATE','DELETE',"
                        + "'TRUNCATE','TRIGGER','REFERENCES']) p where has_table_privilege('" + user + "','"
                        + qualified(t, true) + "',p)");
                Set<String> expected = new HashSet<>();
                Matcher m = PERMISSION.matcher(tokens);
                while (m.find()) if (m.group(2) == null) expected.add(RIGHTS.get(m.group(1)));
                require(expected.equals(new HashSet<>(privileges)), "Privilege drift " + d + "." + t);
            }
        }
    }

    static void audit() throws Exception {
        conn.setReadOnly(true);
        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        conn.setAutoCommit(false);
        require(scalar("show transaction_read_only").equals("on"), "Audit requires a read-only session");
        validateLayout();
        List<String> errors = new ArrayList<>();
        try (Statement s = conn.createStatement()) {
            s.setQueryTimeout(45);
            try (ResultSet rs = s.executeQuery(Files.readString(Path.of("audit.sql")))) {
                while (rs.next()) {
                    String key = rs.getString(1);
                    long count = rs.getLong(2);
                    System.out.println(key + "=" + count);
                    if (key.startsWith("error.") && count > 0) errors.add(key);
                }
            }
        }
        conn.rollback();
        require(errors.isEmpty(), "Inconsistent counts " + errors);
        System.out.println("PASS read-only audit. A zero denominator is not functional coverage.");
    }
    static void validateDetails(String d) throws SQLException {
        String user = role(d);
        require(list("select roleid from pg_auth_members where member='" + user
                + "'::regrole").isEmpty(), "Unexpected role inheritance " + user);
        String scope = " where n.nspname in (" + SCHEMAS + ")";
        require(list("select c.relname from pg_class c join pg_namespace n on n.oid=c.relnamespace" + scope
                + " and c.relispartition and has_table_privilege('" + user + "',c.oid,"
                + "'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER,REFERENCES')").isEmpty(),
                "Direct partition grant " + user);
        var cols = list("""
                select c.relname||'.'||a.attname||'.'||x.privilege_type
                from pg_attribute a join pg_class c on c.oid=a.attrelid
                join pg_namespace n on n.oid=c.relnamespace
                cross join lateral aclexplode(a.attacl) x
                """ + scope + " and x.grantee in (0,'" + user + "'::regrole)");
        var expected = new TreeSet<String>();
        for (var entry : MATRIX.entrySet()) {
            Matcher m = PERMISSION.matcher(entry.getValue().get(d));
            while (m.find()) if (m.group(2) != null) {
                String spec = m.group(2);
                for (String column : spec.substring(1, spec.length() - 1).split(","))
                    expected.add(entry.getKey() + "." + column + "." + RIGHTS.get(m.group(1)));
            }
        }
        require(new TreeSet<>(cols).equals(expected), "Unexpected column grants " + user);
        var functions = list("select p.proname from pg_proc p join pg_namespace n on p.pronamespace=n.oid"
                + scope + " and has_function_privilege('" + user + "',p.oid,'EXECUTE')");
        expected.clear();
        EXECUTE.forEach((name, domains) -> {
            if (Arrays.asList(domains.split(",")).contains(d)) expected.add("cw_" + name);
        });
        require(new TreeSet<>(functions).equals(expected), "Unexpected routine grant " + user);
        require(list("select c.relname from pg_class c join pg_namespace n on n.oid=c.relnamespace" + scope
                + " and case when c.relkind='S' then has_sequence_privilege('" + user + "',c.oid,'SELECT,UPDATE') end").isEmpty(),
                "Unsafe sequence access " + user);
        System.out.println("PASS ACL " + user + " tables=" + MATRIX.size() + " explicitColumns=" + cols.size()
                + " callableRoutines=" + functions.size());
    }


    /** Isolated fixture only. The online verify/refresh paths never stage a candidate. */
    static void rehearseCandidate() throws SQLException {
        String insert = """
                insert into cw_release(id,project,agent_key,revision,spec,created_by)
                values ('17000000-0000-0000-0000-000000000001','lab','candidate',2,'{"v":2}','operator')
                on conflict(project,agent_key,revision) do nothing
                """;
        denied(insert); // no rule
        exec("""
                insert into cw_agent_regression(project,agent_key,revision,enabled,client,actor,max_age_minutes)
                values('lab','candidate',1,false,'fixture','operator',60)
                """);
        denied(insert); // disabled
        exec("""
                update cw_agent_regression set enabled=true,revision=2,suite_id='14000000-0000-0000-0000-000000000001'
                where project='lab' and agent_key='candidate'
                """);
        denied(insert.replace(",2,", ",3,"));
        denied(insert.replace("{\"v\":2}", "{\"v\":3}"));
        denied(insert.replace("'operator'", "'someone_else'"));
        denied(insert.replace("created_by)", "created_by,created_at)")
                .replace("'operator')", "'operator',clock_timestamp())"));
        denied(insert); // enabled rule but no job bound at COMMIT
        require(scalar("select count(*) from cw_release where agent_key='candidate' and revision=2").equals("0"),
                "Rejected insert left a release behind");
        conn.setAutoCommit(false);
        try {
            exec("select revision from cw_agent where project='lab' and agent_key='candidate' for update");
            exec(insert);
            exec("""
                    insert into cw_eval_job(id,project,client,actor,idem,request,suite_id,title,mode,priority,
                            total,agent_key,release_id)
                    values('18000000-0000-0000-0000-000000000001','lab','fixture','operator','gate-demo',
                            '{}','14000000-0000-0000-0000-000000000001','demo','LIVE',3,1,'candidate',
                            '17000000-0000-0000-0000-000000000001');
                    update cw_agent_regression set job_id='18000000-0000-0000-0000-000000000001'
                    where project='lab' and agent_key='candidate'
                    """);
            conn.commit();
        } finally {
            conn.rollback();
            conn.setAutoCommit(true);
        }
        exec(insert); // idempotent replay
        denied("update cw_release set spec='{}' where agent_key='candidate'");
        denied("delete from cw_release where agent_key='candidate' and revision=2");
        denied("update cw_agent set active_id='17000000-0000-0000-0000-000000000001' where agent_key='candidate'");
        require(scalar("select count(*) from cw_release where agent_key='candidate' and revision=2").equals("1"),
                "Missing or duplicate staged release");
        System.out.println("PASS candidate staging, replay and 10 denied operations");
    }

    static void rehearseStudioPolicy() throws SQLException {
        Connection admin = conn;
        // Original APPROVED ticket belongs to policy v1. Add live, expired and
        // already terminal tickets so the batch must change exactly two rows.
        exec("""
            insert into tool.cw_invocation(id,project,agent_key,release_id,deployment_version,client,requester,
                idem_key,input_hash,revision,claims,required,state,expires_at,purge_at)
            select gen_random_uuid(),'lab','line','11000000-0000-0000-0000-000000000001',1,'fixture','operator',
                k,repeat('a',64),1,'[]',1,s,now()+ttl,now()+interval '2 hours'
            from (values ('b','PENDING',interval '1 hour'),('c','PENDING',interval '-1 hour'),
                ('d','REJECTED',interval '1 hour')) t(k,s,ttl)
            """);
        String invalidate = """
            update cw_invocation set state='INVALIDATED',version=version+1
            where project='lab' and agent_key='line' and state in ('PENDING','APPROVED')
            and expires_at>clock_timestamp()
            """;
        try (var c = DriverManager.getConnection(host + db, role("studio"), password("studio"))) {
            conn = c;
            exec("select id from cw_eval_suite where project='lab' for share");
            exec("select payload from cw_eval_sample where job_id='15000000-0000-0000-0000-000000000001' order by position");
            exec("select * from cw_eval_review where job_id='15000000-0000-0000-0000-000000000001'");
            denied("update cw_eval_suite set id=gen_random_uuid() where project='lab'");
            denied("update cw_eval_sample set payload='{}' where true");
            denied("update cw_eval_review set note='changed' where true");
            exec("insert into cw_invocation_policy values('lab','line',1,'{}',600)");
            denied(invalidate); // ticket policy still current
            conn.setAutoCommit(false);
            try {
                exec("""
                    insert into cw_invocation_policy(project,agent_key,revision,rules,ttl_seconds)
                    values('lab','line',1,'{}',900) on conflict(project,agent_key) do update
                    set revision=cw_invocation_policy.revision+1,rules=excluded.rules,
                        ttl_seconds=excluded.ttl_seconds where cw_invocation_policy.revision=1;
                    insert into cw_invocation_policy_history(project,agent_key,revision,rules,ttl_seconds,changed_by)
                    select project,agent_key,revision,rules,ttl_seconds,'fixture' from cw_invocation_policy
                    where project='lab' and agent_key='line'
                    """);
                deniedInSavepoint(invalidate.replace("state='INVALIDATED'", "state='APPROVED'"));
                deniedInSavepoint(invalidate.replace("version+1", "version+2"));
                deniedInSavepoint(invalidate.replace("version=version+1", "version=version+1,claims='{}'"));
                deniedInSavepoint(invalidate.replace("expires_at>", "expires_at<"));
                deniedInSavepoint(invalidate.replace("in ('PENDING','APPROVED')", "='REJECTED'"));
                try (Statement st = conn.createStatement()) {
                    require(st.executeUpdate(invalidate) == 2, "Expected two stale approvals");
                    require(st.executeUpdate("update cw_inbox_task set state='USED' where project='lab'") == 0,
                            "Direct inbox modification");
                }
                conn.commit();
            } finally {
                conn.rollback();
                conn.setAutoCommit(true);
            }
        } finally {
            conn = admin;
        }
        require(scalar("""
            select count(*) from tool.cw_invocation t
            join iam.cw_inbox_task i on i.project=t.project and i.ref='TOOL:'||t.id
            where i.state='INVALIDATED' and t.state='INVALIDATED'
              and (t.idem_key,t.version) in (('a',3),('b',2))
            """).equals("2"), "Inbox/approval versions diverged");
        System.out.println("PASS Studio: locks, policy history, two invalidations, blocked direct inbox and 9 denied writes");
    }
    static void deniedInSavepoint(String sql) throws SQLException {
        Savepoint before = conn.setSavepoint();
        try { denied(sql); } finally { conn.rollback(before); }
    }
    static void rehearse() throws Exception {
        Connection admin = conn;
        for (String d : DOMAINS) {
            try (Connection c = DriverManager.getConnection(host + db, role(d), password(d))) {
                conn = c;
                exec("insert into cw_audit(project,client,actor,action,target) values ('lab','fixture','operator','verify','line')");
                if (KINDS.containsKey(d)) {
                    String kind = KINDS.get(d).split(",")[0];
                    String epoch = scalar("select epoch from cw_cache_revision where project='lab'");
                    exec("insert into cw_resource(project,kind,resource_key,revision,enabled)"
                            + " values('lab'," + kind + ",'branch',1,true) on conflict do nothing");
                    exec("insert into cw_resource_version(project,kind,resource_key,revision,config,created_by)"
                            + " values('lab'," + kind + ",'branch',1,'{}','fixture')");
                    require(!scalar("select epoch from cw_cache_revision where project='lab'").equals(epoch),
                            "Cache epoch did not change");
                    denied("insert into cw_resource values('lab'," + (d.equals("model") ? "'GUARD'" : "'MODEL'")
                            + ",'denied',1,true)");
                }
                if (Set.of("studio", "runtime", "knowledge").contains(d))
                    exec("insert into cw_admission(id,project,actor,kind,decision,revision,lock_us)"
                            + " values(gen_random_uuid(),'lab','fixture','RUN','ALLOW',1,0)");
                if (Set.of("model", "runtime", "knowledge").contains(d)) {
                    String ticket = UUID.randomUUID().toString();
                    exec("select * from cw_reserve_once('lab','" + ticket
                            + "','13000000-0000-0000-0000-000000000001','lab','fixture',4,8,'VERIFY',1000,true)");
                    exec("select * from cw_settle_once('lab','" + ticket
                            + "',3,2,0,'REPORTED','OK',11,current_date,0,true)");
                }
                if (Set.of("runtime","evaluation","iam","tool").contains(d)) {
                    exec("select project from cw_agent where project='lab' for share");
                    denied("update cw_agent set project='bad' where project='lab'");
                }
                if (d.equals("studio")) exec("""
                        insert into cw_agent(project,agent_key,draft,revision)
                        values('lab','candidate','{"v":2}',2);
                        insert into cw_release(id,project,agent_key,revision,spec,created_by)
                        values(gen_random_uuid(),'lab','candidate',1,'{"v":1}','fixture')
                        """);
                if (d.equals("evaluation")) rehearseCandidate();
                if (d.equals("tool")) {
                    exec("""
                        insert into cw_mcp_registration(project,alias,status,config,contract,endpoint,parameter,submitted_by)
                        values ('lab','line','PENDING','{}','{}','https://invalid.invalid','id','fixture');
                        update cw_mcp_registration set status='APPROVED' where project='lab';
                        insert into cw_invocation(id,project,agent_key,release_id,deployment_version,client,requester,
                            idem_key,input_hash,revision,claims,required,expires_at,purge_at)
                        values('16000000-0000-0000-0000-000000000001','lab','line',
                            '11000000-0000-0000-0000-000000000001',1,'fixture','operator','a',repeat('a',64),
                            1,'[]',1,now()+interval '1 hour',now()+interval '2 hours');
                        insert into cw_invocation_vote(id,reviewer,client,owner,action,reason)
                        values('16000000-0000-0000-0000-000000000001','reviewer','review',true,'APPROVE','ok');
                        update cw_invocation set state='APPROVED',version=version+1 where project='lab'
                        """);
                    denied("insert into cw_inbox_task(project,ref,requester,title,opened_at,state)"
                            + " values ('lab','FAKE:1','other','ref',now(),'PENDING')");
                }
                if (d.equals("runtime")) exec("""
                        insert into cw_flow(id,project,client,actor,flow_key,revision,idem,payload,cursor_key,status,due_at)
                        values(gen_random_uuid(),'lab','fixture','operator','line',1,'demo','{}','start',
                               'APPROVAL',now()+interval '1 hour')
                        """);
                if (d.equals("evaluation"))
                    exec("insert into cw_job_outbox(id,kind) values('15000000-0000-0000-0000-000000000001','EVAL')");
                System.out.println("PASS rehearsal " + d);
            } finally {
                conn = admin;
            }
        }
        require(scalar("select count(*) from iam.cw_inbox_task").equals("3"), "Inbox trigger mismatch");
        require(scalar("select count(*) from model.cw_usage where outcome='OK'").equals("3"), "Settlement mismatch");
        require(scalar("select count(*) from studio.cw_resource").equals("14"), "Partition mismatch");
        rehearseStudioPolicy();
    }
    static void denied(String sql) throws SQLException {
        try {
            exec(sql);
            throw new IllegalStateException("Unexpectedly allowed " + sql);
        } catch (SQLException refused) {
            if (!"42501".equals(refused.getSQLState())) throw refused;
        }
    }

    /** EXPLAIN without ANALYZE checks planning/permissions and never executes business DML. */
    static void checkWorkerPermissions(String domain) throws SQLException, IOException {
        for (String line : Files.readAllLines(Path.of("probes.tsv"))) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] fields = line.split("\t", 3);
            require(fields.length == 3 && !fields[2].contains(";"), "Only one plan per worker probe");
            if (!List.of(fields[0].split(",")).contains(domain)) continue;
            try {
                exec("explain " + fields[2]);
            } catch (SQLException failure) {
                throw new IllegalStateException("Permission probe " + domain + "/" + fields[1], failure);
            }
        }
    }
    // Exercise both trigger guards only if a canary has actually been created in the local lab.
    // Leave all business records untouched even if a guard has regressed.
    static void verifyTripFence() throws SQLException {
        if (!scalar("select exists(select from cw_rollout)").equals("t")) return;
        conn.setAutoCommit(false);
        try {
            exec("set local lock_timeout='2s'");
            denied("update cw_rollout set status='PROMOTED',version=version+1 "
                    + "where ctid=(select ctid from cw_rollout limit 1)");
            conn.rollback();
            exec("set local lock_timeout='2s'");
            denied("update cw_agent set deployment_version=deployment_version+1,linear_release=false "
                    + "where ctid=(select ctid from cw_agent limit 1)");
            System.out.println("PASS Runtime denied promotion and independent route mutation");
        } finally {
            conn.rollback();
            conn.setAutoCommit(true);
        }
    }

    static void verify() throws Exception {
        validateLayout();
        for (String d : DOMAINS) {
            try (Connection c = DriverManager.getConnection(host + db, role(d), password(d))) {
                conn = c;
                require(scalar("select current_user").equals(role(d)), "Unexpected session role");
                for (String t : HOMES.keySet())
                    require(scalar("select '" + t + "'::regclass::oid='" + visibleName(t,d)
                            + "'::regclass::oid").equals("t"), "Wrong search_path " + d + "." + t);
                if (!d.equals("iam")) {
                    exec("select username,mfa_secret is not null from cw_account limit 0");
                    exec("select project,member,scope_id from cw_member limit 0");
                    denied("select mfa_secret from iam.cw_account limit 0");
                    denied("select secret_hash from iam.cw_member limit 0");
                    denied("select secret_hash from iam.cw_delegation limit 0");
                    denied("select token_hash from iam.cw_console_ticket limit 0");
                }
                checkWorkerPermissions(d);
                if (d.equals("runtime") && db.equals("cw_accept87")) verifyTripFence();
                String probe = switch (d) {
                    case "studio" -> "cw_agent";
                    case "model" -> "cw_usage";
                    case "knowledge" -> "cw_kb";
                    case "tool" -> "cw_invocation";
                    case "evaluation" -> "cw_eval_suite";
                    case "runtime" -> "cw_run";
                    default -> "cw_account";
                };
                exec("select * from " + probe + " limit 0");
                denied("select * from public.flyway_schema_history limit 0");
                denied("delete from cw_audit where false");
                denied(d.equals("iam") ? "update cw_agent set revision=revision where false"
                        : "update iam.cw_account set enabled=enabled where false");
                System.out.println("PASS " + d + " login + original names + denied writes");
            }
        }
    }
}
