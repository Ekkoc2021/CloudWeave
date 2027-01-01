import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Standalone observer for isolated local rehearsals. Never add these credentials to a service. */
class LocalAudit {
    private static final String BUSINESS = switch (System.getenv().getOrDefault("CW_REHEARSAL_DB", "cw_split87")) {
        case "cw_split87" -> "cw_split87";
        case "cw_accept87" -> "cw_accept87";
        case "cw_schema_105final" -> "cw_schema_105final";
        case "cw_schema_118a" -> "cw_schema_118a";
        default -> throw new IllegalArgumentException("Unknown local rehearsal database");
    };
    private static final boolean ISOLATED = BUSINESS.equals("cw_schema_118a");
    private static final String HOST = "jdbc:postgresql://127.0.0.1:58487/";
    private static final Set<String> TERMINAL = Set.of("failed", "completed", "cancelled");
    private final Path secrets;

    LocalAudit(Path secrets) {
        this.secrets = secrets;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw usage();
        var audit = new LocalAudit(Path.of(args[0]));
        String project = args.length < 3 ? null : args[2];
        if (project != null && (project.isBlank() || project.length() > 64)) throw usage();
        if (ISOLATED && (!"isolated".equals(System.getenv("CW_SOAK"))
                || !"58487".equals(System.getenv("CW_DB_PORT"))
                || !"line-a".equals(project)))
            throw new IllegalArgumentException("Only the synthetic stage 118 project is supported");
        switch (args[1]) {
            case "check" -> {
                if (!ISOLATED || args.length != 3) throw usage();
                try (var runtime = audit.ledger(true, true); var model = audit.ledger(false, true)) {
                    audit.runs(project);
                }
                System.out.println("PASS isolated Online and reservation identities");
            }
            case "report" -> {
                if (args.length > 3) throw usage();
                audit.report(project);
            }
            case "pair" -> {
                if (args.length != 5 || !Set.of("CANCELLED", "RELEASED").contains(args[4])) throw usage();
                audit.assertPair(project, UUID.fromString(args[3]), args[4]);
            }
            case "freeze" -> {
                if (args.length != 3) throw usage();
                audit.freeze(project);
            }
            case "restore" -> {
                if (args.length != 4) throw usage();
                audit.restore(project, UUID.fromString(args[3]));
            }
            default -> throw usage();
        }
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Expected secretDirectory report [project] | pair project run state | freeze project | restore project changeId");
    }

    private Connection ledger(boolean runtime, boolean readOnly) throws Exception {
        String db = BUSINESS.equals("cw_split87") ? (runtime ? "cw_msr" : "cw_msm")
                : BUSINESS + (runtime ? "_r" : "_m");
        var connection = DriverManager.getConnection(HOST + db, db, Files.readString(secrets.resolve(db + ".pw")).trim());
        try {
            connection.setReadOnly(readOnly);
            connection.setAutoCommit(false);
            try (var query = connection.createStatement();
                 var row = query.executeQuery(
                         "select domain,current_database(),current_user,session_user from cw_reservation_owner")) {
                if (!row.next() || !row.getString(1).equals(runtime ? "runtime" : "model")
                        || !db.equals(row.getString(2)) || !db.equals(row.getString(3))
                        || !db.equals(row.getString(4))) {
                    throw new IllegalStateException("Wrong reservation owner");
                }
            }
            return connection;
        } catch (Exception error) {
            connection.close();
            throw error;
        }
    }

    private void freeze(String project) throws Exception {
        var marker = UUID.randomUUID();
        try (var db = ledger(false, false); var change = db.prepareStatement("""
                insert into cw_reservation_pool(project, capacity_limit, limit_until, change_id)
                values (?, 0, clock_timestamp() + interval '5 minutes', ?)
                on conflict (project) do update set capacity_limit=0,
                    limit_until=excluded.limit_until, change_id=excluded.change_id
                where cw_reservation_pool.capacity_limit is null
                   or cw_reservation_pool.limit_until <= clock_timestamp()
                """)) {
            change.setQueryTimeout(5);
            change.setString(1, project);
            change.setObject(2, marker);
            if (change.executeUpdate() != 1) throw new IllegalStateException("Existing project limit preserved");
            db.commit();
            System.out.println("Model cap=0 for 5 minutes. change_id=" + marker);
        }
    }

    private void restore(String project, UUID marker) throws Exception {
        try (var db = ledger(false, false); var change = db.prepareStatement("""
                update cw_reservation_pool set capacity_limit=null, limit_until=null, change_id=null
                where project=? and change_id=? and capacity_limit=0 and limit_until is not null
                """)) {
            change.setQueryTimeout(5);
            change.setString(1, project);
            change.setObject(2, marker);
            if (change.executeUpdate() != 1) throw new IllegalStateException("Change not found, limits unchanged");
            db.commit();
            System.out.println("Model cap restored.");
        }
    }

    private record Run(String project, UUID id) {}
    private record Batch(Run run, String xid) {}
    private record Row(String state, long tokens, long units, long branch, boolean releasing) {
        boolean closed() { return state.equals("CANCELLED") || state.equals("RELEASED"); }
    }

    private Map<Run, String> runs(String project) throws SQLException {
        String name = BUSINESS + (ISOLATED ? "_online" : "");
        String user = System.getenv().getOrDefault("CW_DB_USER", "");
        if (!user.equals(name + "_runtime") && (ISOLATED || !user.equals("cw_probe")))
            throw new IllegalArgumentException("Expected a scoped rehearsal Runtime login");
        var result = new HashMap<Run, String>();
        try (var db = DriverManager.getConnection(HOST + name, user, System.getenv("CW_DB_PASSWORD"))) {
            db.setReadOnly(true);
            db.setAutoCommit(false);
            if (ISOLATED) {
                try (var query = db.createStatement();
                     var row = query.executeQuery("""
                             select current_database(),current_user,session_user,active,source_db
                             from online.cw_online_owner
                             """)) {
                    if (!row.next() || !name.equals(row.getString(1)) || !user.equals(row.getString(2))
                            || !user.equals(row.getString(3)) || !row.getBoolean(4)
                            || !BUSINESS.equals(row.getString(5))) {
                        throw new IllegalStateException("Unexpected Online runtime owner or activation");
                    }
                }
            }
            String table = ISOLATED ? "runtime.cw_run" : "cw_run";
            try (var query = db.prepareStatement("select project,id,status from " + table + filter(project))) {
                if (project != null) query.setString(1, project);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        result.put(new Run(rows.getString(1), rows.getObject(2, UUID.class)), rows.getString(3));
                    }
                }
            }
        }
        return result;
    }

    private String filter(String project) {
        return project == null ? "" : " where project=?";
    }

    private Map<Batch, Row> rows(boolean runtime, String project) throws Exception {
        var result = new HashMap<Batch, Row>();
        var counts = new TreeMap<String, Integer>();
        try (var db = ledger(runtime, true);
             var query = db.prepareStatement("""
                     select project,run_id,xid,state,tokens,units,branch_id,release_requested from cw_reservation
                     """ + filter(project))) {
            if (project != null) query.setString(1, project);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var run = new Run(rows.getString(1), rows.getObject(2, UUID.class));
                    var row = new Row(rows.getString(4), rows.getLong(5), rows.getLong(6),
                            rows.getLong(7), rows.getBoolean(8));
                    result.put(new Batch(run, rows.getString(3)), row);
                    counts.merge(row.state(), 1, Integer::sum);
                }
            }
        }
        System.out.println((runtime ? "runtime=" : "model=") + counts);
        return result;
    }

    private void assertPair(String project, UUID number, String expected) throws Exception {
        var run = new Run(project, number);
        var runtime = rows(true, project);
        var model = rows(false, project);
        var ids = new HashSet<>(runtime.keySet());
        ids.addAll(model.keySet());
        ids.removeIf(key -> !key.run().equals(run));
        if (ids.size() != 1) throw new IllegalStateException("Expected a single transaction for this run");
        Batch key = ids.iterator().next();
        Row slot = runtime.get(key);
        Row budget = model.get(key);
        if (key.xid().isBlank() || slot == null || budget == null || slot.branch() == budget.branch()
                || !slot.state().equals(expected) || !budget.state().equals(expected)) {
            throw new IllegalStateException("Reservation branches do not agree");
        }
        if (ISOLATED) {
            String actual = runs(project).get(run);
            boolean released = expected.equals("RELEASED");
            if (!(released ? "completed" : "failed").equals(actual)
                    || slot.tokens() <= 0 || slot.units() != 1
                    || (released && (slot.tokens() != budget.tokens() || budget.tokens() != budget.units()))
                    || (!released && (budget.tokens() != 0 || budget.units() != 0))) {
                throw new IllegalStateException("Unexpected Online status or TCC slot/token quantities");
            }
        }
        System.out.println("PASS paired branches " + expected + " for " + number);
    }

    private void report(String project) throws Exception {
        var runs = runs(project);
        var runtime = rows(true, project);
        var model = rows(false, project);
        var keys = new HashSet<>(runtime.keySet());
        keys.addAll(model.keySet());
        int missingRun = 0, missingRuntime = 0, missingModel = 0, localReject = 0, mismatch = 0;
        int terminalActive = 0, pending = 0, active = 0, released = 0, rolledBack = 0;
        for (Batch key : keys) {
            var slot = runtime.get(key);
            var budget = model.get(key);
            String status = runs.get(key.run());
            if (status == null) missingRun++;
            if ((slot != null && !slot.closed()) || (budget != null && !budget.closed())) {
                active++;
                if (status != null && TERMINAL.contains(status)) terminalActive++;
            }
            if (slot == null) {
                missingRuntime++;
            } else if (budget == null) {
                // Runtime rejection short-circuits prepare. Its Cancel has no Model counterpart.
                if (slot.state().equals("CANCELLED") && slot.units() == 0) localReject++;
                else missingModel++;
            } else if (slot.branch() == budget.branch()) {
                mismatch++;
            } else if (slot.state().equals("CANCELLED") && budget.state().equals("CANCELLED")) {
                rolledBack++;
            } else if (slot.tokens() != budget.tokens() || slot.units() != 1 || budget.units() != budget.tokens()) {
                mismatch++;
            } else if (slot.state().equals("RELEASED") && budget.state().equals("RELEASED")) {
                released++;
            } else if (slot.releasing() || slot.state().equals("HELD") || slot.state().equals("CONFIRMED")) {
                pending++;
            } else if (!slot.state().equals("READY") || !budget.state().equals("CONFIRMED")) {
                mismatch++;
            }
        }
        System.out.printf("runs=%d batches=%d pairedReleased=%d pairedCancelled=%d runtimeOnlyReject=%d active=%d pending=%d%n",
                runs.size(), keys.size(), released, rolledBack, localReject, active, pending);
        System.out.printf("missingRun=%d missingRuntime=%d missingModel=%d mismatch=%d activeAfterTerminal=%d%n",
                missingRun, missingRuntime, missingModel, mismatch, terminalActive);
        if (missingRun + missingRuntime + missingModel + mismatch + terminalActive > 0) {
            throw new IllegalStateException("Differences detected. Repeat after drain before investigating.");
        }
    }
}
