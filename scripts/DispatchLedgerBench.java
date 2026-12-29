import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Run with JDK 21 and the PostgreSQL JDBC jar on the classpath, isolated loopback DB only.
 * Measures PostgreSQL execution time, not HTTP latency. No platform tables are read or changed.
 */
public class DispatchLedgerBench {
    static final int WARMUP = 4, ROUNDS = 21;
    static final String OLD = "pg_temp.ledger_before", NEW = "pg_temp.ledger_after";
    static final Pattern MS = Pattern.compile("\"Execution Time\"\\s*:\\s*([0-9.]+)");

    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        String url = env.getOrDefault("CW_DB_URL", "");
        if (!"isolated".equals(env.get("CW_SOAK"))
                || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[1-9][0-9]{0,4}/[a-zA-Z0-9_]+"))
            throw new IllegalArgumentException("Requires CW_SOAK=isolated and loopback CW_DB_URL");
        try (Connection c = DriverManager.getConnection(
                url, env.get("CW_DB_USER"), env.get("CW_DB_PASSWORD"))) {
            c.setAutoCommit(false);
            try (Statement sql = c.createStatement()) {
                sql.execute("set local statement_timeout='30s'");
                sql.execute("set local search_path = pg_temp, pg_catalog");
                populate(sql);
                compare(sql);
            } finally {
                c.rollback();
            }
        }
    }

    static void populate(Statement sql) throws SQLException {
        // Approval-time ties are deliberate. The oldest pending work is outside the newest 60k.
        sql.execute("""
                create temporary table ledger_before on commit drop as
                select md5('order-'||n)::uuid id,md5('flow-'||n)::uuid flow_id,
                       case when n%4=0 then 'line-b' else 'line-a' end project,
                       'WO-AUDIT-'||n ticket, 'dispatch'::text node, 1::bigint expected,
                       2::bigint version, 3 checks, 'fixture'::text detail, 'owner'::text reviewer,
                       null::text undo_by, null::text reason,
                       case when n%997=0 and n<=40000 then 'MANUAL' else 'COMPENSATED' end state,
                       timestamptz '2025-01-01 00:00:00Z'+(n/10)*interval '1 second' approvals_at,
                       case when n%997=0 and n<=40000 then
                         timestamptz '2025-01-02 00:00:00Z'+(n/10)*interval '1 second' end manual_since
                from generate_series(1,100000) n
                """);
        sql.execute("create temporary table ledger_after on commit drop as select * from " + OLD);
        // Keep the row shape fixed to isolate the index change from migration effects.
        for (String table : List.of(OLD, NEW))
            sql.execute("alter table " + table + " add primary key(id)");
        sql.execute("create index ledger_old on " + OLD + " (project, approvals_at desc)");
        sql.execute("create index ledger_page on " + NEW + " (project, approvals_at desc,id desc)");
        sql.execute("create index ledger_state on " + NEW
                + " (project,state,approvals_at desc,id desc) include(manual_since)");
        sql.execute("analyze " + OLD);
        sql.execute("analyze " + NEW);
    }

    static void compare(Statement sql) throws SQLException {
        String select = """
                select id,flow_id,node,ticket,expected,state,version,checks,detail,reviewer,
                       approvals_at,undo_by,reason from %s where project='line-a'
                """;
        String latest = select.formatted(OLD) + " order by approvals_at desc limit 100";
        String order = " order by approvals_at desc,id desc";
        String pending = select + " and state='MANUAL'" + order + " limit 26";
        var oldManual = pending.formatted(OLD);
        var newManual = pending.formatted(NEW);
        var offset = select.formatted(NEW) + order + " offset 60000 limit 26";
        String anchor = scalar(sql,"select id from " + NEW + " where project='line-a'"
                + order + " offset 59999 limit 1");
        UUID id = UUID.fromString(anchor);
        var seek = select.formatted(NEW)
                + " and (approvals_at,id)<(select approvals_at,id from " + NEW
                + " where project='line-a' and id='" + id + "')" + order + " limit 26";
        String manualCount = scalar(sql,"select count(*) from " + OLD
                + " where project='line-a' and state='MANUAL'");
        String visible = scalar(sql,"select count(*) from (" + latest + ") q where state='MANUAL'");
        if (!visible.equals("0") || !manualCount.equals("30")
                || !ids(sql, oldManual).equals(ids(sql, newManual))
                || !ids(sql, offset).equals(ids(sql, seek)))
            throw new AssertionError("Fixture or page identities changed");
        var queries = List.of(
                new Sample("legacyNewest100", latest),
                new Sample("manualOldIndex", oldManual),
                new Sample("manualNewIndex", newManual),
                new Sample("offset60000", offset),
                new Sample("seek60000", seek),
                new Sample("manualSummary", """
                        select count(*), bool_or(manual_since is null),
                               floor(extract(epoch from statement_timestamp()
                                   - min(coalesce(manual_since, approvals_at))))::bigint
                        from pg_temp.ledger_after where project='line-a' and state='MANUAL'
                        """));
        for (int i = 0; i < WARMUP + ROUNDS; i++)
            for (int j = 0; j < queries.size(); j++)
                queries.get((j+i) % queries.size()).run(sql, i >= WARMUP);
        System.out.printf(Locale.ROOT,
                """
                {"rows":100000,"inProject":75000,"manual":%s,"legacyVisible":%s,
                 "warmup":%d,"rounds":%d,"metric":"PostgreSQL EXPLAIN ANALYZE execution ms",
                 "samples":[%s]}
                """,manualCount,visible,WARMUP,ROUNDS,
                String.join(",\n",queries.stream().map(Sample::json).toList()));
    }

    static String scalar(Statement sql,String query) throws SQLException {
        try (var rs = sql.executeQuery(query)) {
            if (!rs.next()) throw new AssertionError("Expected one row");
            return rs.getString(1);
        }
    }

    static List<String> ids(Statement sql,String query) throws SQLException {
        try (var rs = sql.executeQuery(query)) {
            var ids = new ArrayList<String>();
            while (rs.next()) ids.add(rs.getString("id"));
            if (ids.size() != 26) throw new AssertionError("Incomplete synthetic page");
            return ids;
        }
    }

    static class Sample {
        final String label, query;
        final List<Double> values = new ArrayList<>();
        String plan;

        Sample(String label,String query) {
            this.label = label;
            this.query = query;
        }

        void run(Statement sql,boolean measure) throws SQLException {
            plan = scalar(sql,"explain (analyze,buffers,timing off,format json) " + query);
            var m = MS.matcher(plan);
            if (!m.find()) throw new AssertionError("Missing execution time");
            if (measure) values.add(Double.parseDouble(m.group(1)));
        }

        String json() {
            var sorted = values.stream().sorted().toList();
            return String.format(Locale.ROOT,
                    "{\"name\":\"%s\",\"p50\":%.3f,\"p95\":%.3f,\"ms\":%s,\"lastPlan\":%s}",
                    label,sorted.get(ROUNDS/2),sorted.get((int)Math.ceil(.95*ROUNDS)-1),values,plan);
        }
    }
}
