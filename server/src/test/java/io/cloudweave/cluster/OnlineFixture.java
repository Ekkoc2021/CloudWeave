package io.cloudweave.cluster;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Locale;
import java.util.function.Supplier;

/** Dedicated online handoff rehearsal only. Requires role-specific credentials outside the repo. */
public final class OnlineFixture implements OnlineStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public OnlineFixture(String domain) {
        String source = System.getenv("CW_ONLINE_TEST_DB");
        if (source == null || !source.matches("cw_schema_105[a-z0-9_]{1,22}"))
            throw new IllegalArgumentException("Expected isolated rehearsal database");
        var db = source + "_online";
        var pool = new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + Integer.parseInt(
                        System.getenv().getOrDefault("CW_DB_PORT", "58487")) + "/" + db,
                db + "_" + domain,
                System.getenv("CW_ONLINE_" + domain.toUpperCase(Locale.ROOT) + "_PASSWORD"));
        jdbc = new JdbcTemplate(pool);
        transaction = new TransactionTemplate(new JdbcTransactionManager(pool));
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "select active and source_db=? from cw_online_owner", Boolean.class, source)))
            throw new IllegalStateException("Expected the matching active Online pair");
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    public <T> T transaction(Supplier<T> work) {
        return transaction.execute(status -> work.get());
    }
}
