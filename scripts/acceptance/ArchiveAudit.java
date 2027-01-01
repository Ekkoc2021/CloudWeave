import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Two read-only observers. No SQL, arbitrary connection string or secret on argv. */
class ArchiveAudit {
    public static void main(String[] args) throws Exception {
        String db = System.getenv("CW_REHEARSAL_DB");
        int port = Integer.parseInt(System.getenv("CW_DB_PORT"));
        boolean isolated = "cw_schema_118a".equals(db);
        if (!("cw_schema_105final".equals(db) || isolated) || port < 1024 || port > 65535
                || isolated && (port != 58487 || !"isolated".equals(System.getenv("CW_SOAK"))))
            throw new IllegalArgumentException("Expected the isolated stage 111 or 118 pair");
        boolean check = isolated && args.length == 1 && "check".equals(args[0]);
        if (!check && (args.length != 2 || !Set.of("archived", "erased").contains(args[1])))
            throw new IllegalArgumentException("Expected run ID and archive phase");
        String base = "jdbc:postgresql://127.0.0.1:" + port + "/" + db;
        String primaryUser = db + (isolated ? "_studio" : "_runtime");
        String hotUser = db + "_online_runtime";
        try (var control = DriverManager.getConnection(base, primaryUser, System.getenv("CW_DB_PASSWORD"));
             var online = DriverManager.getConnection(base + "_online", hotUser, System.getenv("CW_ONLINE_PASSWORD"))) {
            readOnly(control, db, primaryUser);
            readOnly(online, db + "_online", hotUser);
            if (isolated) {
                try (var query = online.createStatement();
                     var rs = query.executeQuery("select active,source_db from online.cw_online_owner")) {
                    if (!rs.next() || !rs.getBoolean(1) || !db.equals(rs.getString(2)))
                        throw new AssertionError("Unexpected Online activation or source database");
                }
            }
            if (check) return;
            UUID run = UUID.fromString(args[0]);
            boolean erased = "erased".equals(args[1]);
            // Before isolation the runtime tables lived in control. The new Online login owns
            // runtime rows, event pointers, bodies and the committed deletion queue.
            Connection runtime = isolated ? online : control;
            UUID release;
            String agent;
            try (var query = runtime.prepareStatement("""
                    select release_id,agent_key from runtime.cw_run where id=? and project='line-a'
                    """)) {
                query.setObject(1, run);
                try (var result = query.executeQuery()) {
                    if (!result.next()) throw new AssertionError("Missing synthetic run");
                    release = result.getObject(1, UUID.class);
                    agent = result.getString(2);
                }
            }
            String expected = isolated ? fingerprint(control, """
                    select encode(sha256(convert_to(spec::text, 'UTF8')), 'hex')
                    from studio.cw_release where project='line-a' and id=? and agent_key=?
                    """, release, agent) : null;
            for (int retry = 0; retry < 90; retry++) {
                var pointers = sequences(runtime, """
                        select seq from runtime.cw_event where run_id=? and kind='answer.delta'
                          and data->>'_cw_online_v1'='true' order by seq
                        """, run);
                int total = count(runtime, """
                        select count(*) from runtime.cw_event where run_id=? and kind='answer.delta'
                        """, run);
                var bodies = sequences(online, """
                        select seq from online.cw_event_body where run_id=? order by seq
                        """, run);
                int pins = count(online, """
                        select count(*) from online.cw_release_snapshot where release_id=? and project='line-a'
                        """, release);
                int pending = count(runtime, "select count(*) from cw_online_guard.cw_event_erasure where run_id=?", run);
                if (pins == 1 && pending == 0 && total == pointers.size() && pointers.equals(bodies)
                        && (erased ? bodies.isEmpty() : bodies.size() >= 2)) {
                    if (isolated && !expected.equals(fingerprint(online, """
                            select encode(sha256(convert_to(spec::text, 'UTF8')), 'hex')
                            from online.cw_release_snapshot where project='line-a' and release_id=? and agent_key=?
                            """, release, agent))) throw new AssertionError("Release snapshot differs from Studio");
                    System.out.println("PASS snapshot=" + pins + " pointers=" + pointers.size()
                            + " bodies=" + bodies.size() + " pending=" + pending);
                    return;
                }
                Thread.sleep(1000);
            }
            throw new AssertionError("Timed out waiting for matching bodies and committed erasure");
        }
    }

    static void readOnly(Connection db, String name, String user) throws SQLException {
        db.setReadOnly(true);
        db.setAutoCommit(false);
        try (var statement = db.createStatement();
             var rs = statement.executeQuery("select current_database(),current_user,session_user")) {
            if (!rs.next() || !name.equals(rs.getString(1)) || !user.equals(rs.getString(2))
                    || !user.equals(rs.getString(3))) throw new AssertionError("Unexpected archive observer role");
        }
    }

    static String fingerprint(Connection db, String sql, UUID release, String agent) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            statement.setObject(1, release);
            statement.setString(2, agent);
            try (var row = statement.executeQuery()) {
                if (!row.next()) throw new AssertionError("Missing matching project release");
                return row.getString(1);
            }
        }
    }

    static List<Integer> sequences(Connection db, String sql, UUID run) throws SQLException {
        var ids = new ArrayList<Integer>();
        try (var ps = db.prepareStatement(sql)) {
            ps.setObject(1, run);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) ids.add(rs.getInt(1));
            }
        }
        return ids;
    }

    static int count(Connection db, String sql, UUID id) throws SQLException {
        try (var ps = db.prepareStatement(sql)) {
            ps.setObject(1, id);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
