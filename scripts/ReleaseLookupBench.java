import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * JDK 21 + PostgreSQL JDBC. Only temporary fixture tables are used, with rollback on exit.
 * Each pair measures the exact same latest release. Catalog previously mapped all rows into
 * a List before calling findFirst, even though the latest revision was the first row.
 * SQL and JDBC samples come from separate executions. Neither measures an HTTP request.
 */
public class ReleaseLookupBench {
    static final int WARMUP = 6, ROUNDS = 21;
    static final List<Integer> SIZES = List.of(10, 100, 1000, 10000);
    static final Pattern EXECUTION_MS = Pattern.compile("\"Execution Time\"\\s*:\\s*([0-9.]+)");
    static final String PROJECT = "line-a", AGENT = "synthetic-assistant";

    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        String url = env.getOrDefault("CW_DB_URL", "");
        if (!"isolated".equals(env.get("CW_SOAK"))
                || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[1-9][0-9]{0,4}/[a-zA-Z0-9_]+"))
            throw new IllegalArgumentException("Requires CW_SOAK=isolated and loopback CW_DB_URL");

        List<String> results = new ArrayList<>();
        try (var c = DriverManager.getConnection(url, env.get("CW_DB_USER"), env.get("CW_DB_PASSWORD"))) {
            c.setAutoCommit(false);
            try (var sql = c.createStatement()) {
                sql.execute("set local statement_timeout='30s'");
                sql.execute("set local search_path = pg_temp, pg_catalog");
                for (int n : SIZES) {
                    String table = "pg_temp.release_lookup_" + n;
                    populate(sql, table, n);
                    compare(c, table, n, results);
                }
            } finally {
                c.rollback();
            }
        }
        System.out.printf(Locale.ROOT, """
                {"synthetic":true,"warmup":%d,"rounds":%d,"sizes":%s,
                 "target":"latest revision","order":"alternating full/point and explain/fetch",
                 "percentiles":"nearest rank","units":"ms",
                 "sql":"PostgreSQL EXPLAIN ANALYZE execution time, timing off",
                 "jdbc":"executeQuery through full transfer, mapping, lookup and result close",
                 "samples":[%s]}
                """, WARMUP, ROUNDS, SIZES, String.join(",\n", results));
    }

    static void populate(Statement sql, String table, int n) throws SQLException {
        // Same indexes for both alternatives. A small fixed JSONB payload gives rows body width
        // without involving a model, the application schema, or any existing deployment data.
        sql.execute("""
                create temporary table %s (
                    id uuid primary key, project varchar(64) not null, agent_key varchar(64) not null,
                    revision bigint not null, spec jsonb not null, created_at timestamptz not null,
                    created_by varchar(128) not null, unique(project,agent_key,revision),
                    unique(project,agent_key,id)
                ) on commit drop
                """.formatted(table.substring("pg_temp.".length())));
        sql.execute("""
                insert into %s
                select lpad(to_hex(n),32,'0')::uuid,'line-a','synthetic-assistant',n,
                       jsonb_build_object('instructions',repeat('sample ',64),'mode','CHAT'),
                       timestamptz '2026-01-01 00:00:00Z' + n*interval '1 second','fixture'
                from generate_series(1,%d) n
                """.formatted(table, n));
        sql.execute("analyze " + table);
    }

    record Release(UUID id, long revision, Instant createdAt) {}

    static void compare(Connection c, String table, int n, List<String> results) throws SQLException {
        try (var full = new Lookup(c, table, n, false); var point = new Lookup(c, table, n, true)) {
            var expected = new Release(new UUID(0L, n), n, Instant.parse("2026-01-01T00:00:00Z").plusSeconds(n));
            for (int i = 0; i < WARMUP + ROUNDS; i++) {
                var first = (i % 2 == 0) ? full : point;
                var second = (i % 2 == 0) ? point : full;
                boolean explainFirst = (i / 2) % 2 == 0;
                first.run(expected, explainFirst, i >= WARMUP);
                second.run(expected, explainFirst, i >= WARMUP);
            }
            results.add(full.json());
            results.add(point.json());
        }
    }

    static class Lookup implements AutoCloseable {
        final int n;
        final boolean point;
        final PreparedStatement select, explain;
        final Samples sql = new Samples(), jdbc = new Samples();
        String plan;

        Lookup(Connection c, String table, int n, boolean point) throws SQLException {
            this.n = n;
            this.point = point;
            String query = "select id,revision,created_at from " + table
                    + " where project=? and agent_key=?"
                    + (point ? " and revision=?" : " order by revision desc");
            select = c.prepareStatement(query);
            explain = c.prepareStatement("explain (analyze,buffers,timing off,format json) " + query);
            for (var statement : List.of(select, explain)) {
                statement.setString(1, PROJECT);
                statement.setString(2, AGENT);
                if (point) statement.setLong(3, n);
            }
        }

        void run(Release expected, boolean explainFirst, boolean measured) throws SQLException {
            if (explainFirst) measureSql(measured);
            long start = System.nanoTime();
            Release actual = fetch();
            long elapsed = System.nanoTime() - start;
            if (!expected.equals(actual)) throw new AssertionError("Wrong release identity");
            if (measured) jdbc.add(elapsed / 1_000_000.0);
            if (!explainFirst) measureSql(measured);
        }

        void measureSql(boolean measured) throws SQLException {
            try (var rs = explain.executeQuery()) {
                if (!rs.next()) throw new AssertionError("Missing query plan");
                plan = rs.getString(1);
            }
            var value = EXECUTION_MS.matcher(plan);
            if (!value.find()) throw new AssertionError("Missing execution time");
            if (measured) sql.add(Double.parseDouble(value.group(1)));
        }

        Release fetch() throws SQLException {
            try (var rs = select.executeQuery()) {
                if (point) {
                    if (!rs.next()) throw new AssertionError("Missing point result");
                    var release = map(rs);
                    if (rs.next()) throw new AssertionError("Duplicate release");
                    return release;
                }
                var all = new ArrayList<Release>();
                while (rs.next()) all.add(map(rs));
                if (all.size() != n) throw new AssertionError("Incomplete release history");
                return all.stream().filter(row -> row.revision() == n).findFirst().orElseThrow();
            }
        }

        static Release map(ResultSet rs) throws SQLException {
            return new Release(rs.getObject(1, UUID.class), rs.getLong(2), rs.getTimestamp(3).toInstant());
        }

        String json() {
            return String.format(Locale.ROOT, """
                    {"size":%d,"name":"%s","rowsFetched":%d,"sql":%s,"jdbc":%s,"lastPlan":%s}
                    """, n, point ? "byRevision" : "fullHistory", point ? 1 : n,
                                  sql.json(), jdbc.json(), plan).strip();
        }

        public void close() throws SQLException {
            try {
                select.close();
            } finally {
                explain.close();
            }
        }
    }

    static class Samples {
        final List<Double> values = new ArrayList<>();

        void add(double ms) {
            values.add(ms);
        }

        String json() {
            if (values.size() != ROUNDS) throw new AssertionError("Incomplete sample");
            var sorted = values.stream().sorted().toList();
            return String.format(Locale.ROOT, "{\"p50\":%.6f,\"p95\":%.6f,\"ms\":%s}",
                    sorted.get((int) Math.ceil(.50 * ROUNDS) - 1),
                    sorted.get((int) Math.ceil(.95 * ROUNDS) - 1), values);
        }
    }
}
