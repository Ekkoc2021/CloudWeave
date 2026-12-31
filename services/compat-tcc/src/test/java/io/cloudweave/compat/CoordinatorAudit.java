package io.cloudweave.compat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Set;

import static org.awaitility.Awaitility.await;

/** Test observer only. A business service must never connect to the coordinator store. */
final class CoordinatorAudit {
    private CoordinatorAudit() {}

    private record Counts(long globals, long branches, long locks) {
        boolean empty() {
            return globals == 0 && branches == 0 && locks == 0;
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(System.getenv("CW_AUDIT_TC_URL"),
                System.getenv("CW_AUDIT_TC_USER"), System.getenv("CW_AUDIT_TC_PASSWORD"));
    }

    // An empty but unrelated database could otherwise make every cleanup check succeed.
    static void requireActive(String xid) throws SQLException {
        try (Connection db = connect()) {
            db.setReadOnly(true);
            db.setAutoCommit(false);
            if (count(db, Set.of(xid)).globals() != 1) {
                throw new AssertionError("Active XID missing from the configured coordinator store");
            }
        }
    }

    static void awaitCleanup(Set<String> xids) throws Exception {
        try (Connection db = connect()) {
            db.setReadOnly(true);
            db.setAutoCommit(false);
            Counts initial = count(db, xids);
            System.out.println("TC after callback " + initial);
            if (!initial.empty()) {
                // DB mode can defer final session removal to a later coordinator cycle.
                await().alias("Seata global, branch and lock records")
                        .pollInterval(Duration.ofSeconds(2))
                        .atMost(Duration.ofSeconds(165))
                        .until(() -> count(db, xids).empty());
            }
            System.out.println("TC records cleared for " + xids.size() + " synthetic transactions");
        }
    }

    private static Counts count(Connection db, Set<String> xids) throws SQLException {
        var ids = db.createArrayOf("varchar", xids.toArray());
        try (var stmt = db.prepareStatement("""
                with tracked as (select unnest(?::varchar[]) as xid)
                select current_setting('transaction_read_only'),
                  (select count(*) from public.global_table join tracked using (xid)),
                  (select count(*) from public.branch_table join tracked using (xid)),
                  (select count(*) from public.lock_table join tracked using (xid))
                """)) {
            stmt.setQueryTimeout(5);
            stmt.setArray(1, ids);
            try (var rs = stmt.executeQuery()) {
                if (!rs.next() || !"on".equals(rs.getString(1))) throw new SQLException("Read-only check failed");
                return new Counts(rs.getLong(2), rs.getLong(3), rs.getLong(4));
            }
        } finally {
            ids.free();
            db.rollback();
        }
    }
}
