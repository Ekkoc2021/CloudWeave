import java.sql.*;
import java.util.UUID;

/** Isolated, read-only probe. No SQL, hostname, arbitrary connection string or secret on argv. */
class ArchiveAudit {
    public static void main(String[] args) throws Exception {
        String db = System.getenv("CW_REHEARSAL_DB");
        int port = Integer.parseInt(System.getenv("CW_DB_PORT"));
        if (!"cw_schema_105final".equals(db) || port < 1024 || port > 65535)
            throw new IllegalArgumentException("Expected the isolated stage 111 pair");
        UUID run = UUID.fromString(args[0]);
        boolean erased = "erased".equals(args[1]);
        String base = "jdbc:postgresql://127.0.0.1:" + port + "/" + db;
        try (var control = DriverManager.getConnection(base, db + "_runtime", System.getenv("CW_DB_PASSWORD"));
             var online = DriverManager.getConnection(base + "_online", db + "_online_runtime", System.getenv("CW_ONLINE_PASSWORD"))) {
            control.setReadOnly(true);
            online.setReadOnly(true);
            UUID release;
            try (var query = control.prepareStatement("select release_id from runtime.cw_run where id=? and project='line-a'")) {
                query.setObject(1, run);
                try (var result = query.executeQuery()) {
                    if (!result.next()) throw new AssertionError("Missing synthetic run");
                    release = result.getObject(1, UUID.class);
                }
            }
            for (int retry = 0; retry < 90; retry++) {
                int pointers = count(control, "select count(*) from runtime.cw_event where run_id=? and kind='answer.delta' and data->>'_cw_online_v1'='true'", run);
                int bodies = count(online, "select count(*) from online.cw_event_body where run_id=?", run);
                int pins = count(online, "select count(*) from online.cw_release_snapshot where release_id=? and project='line-a'", release);
                int pending = count(control, "select count(*) from cw_online_guard.cw_event_erasure where run_id=?", run);
                if (pins == 1 && pending == 0 && pointers == bodies && (erased ? bodies == 0 : bodies >= 2)) {
                    System.out.println("PASS snapshot=" + pins + " pointers=" + pointers + " bodies=" + bodies + " pending=" + pending);
                    return;
                }
                Thread.sleep(1000);
            }
            throw new AssertionError("Timed out waiting for matching bodies and committed erasure");
        }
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
