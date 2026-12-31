package io.cloudweave.transport;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.cloudweave.cluster.OnlineStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Set;
import java.util.function.Supplier;

/** Keep Boot's primary transaction manager and MyBatis binding exclusive to the management pool. */
@Configuration(proxyBeanMethods = false)
final class OnlineData {
    private static final Set<String> CLIENTS = Set.of("runtime", "model", "knowledge", "tool");
    private final String domain;
    private final String source;

    OnlineData(JdbcTemplate primary, @Value("${cw.domain}") String domain,
               @Value("${cw.online.enabled:false}") boolean enabled) {
        this.domain = domain;
        if (!CLIENTS.contains(domain)) {
            if (enabled) throw new IllegalStateException("Online access is not assigned to " + domain);
            source = null;
            return;
        }
        // Detect an omitted or stale launcher configuration before serving any requests.
        var state = primary.queryForMap("""
                select current_database() as db, to_regnamespace('cw_online_guard') is not null as frozen,
                       (select count(*) from pg_trigger where tgname='cutover_online_frozen'
                        and tgtype=62 and tgenabled='O') as fences
                """);
        source = (String) state.get("db");
        if (!Boolean.valueOf(enabled).equals(state.get("frozen"))
                || ((Number) state.get("fences")).intValue() != (enabled ? 2 : 0))
            throw new IllegalStateException("Check Online handoff and cw.online.enabled before startup");
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "cw.online.enabled", havingValue = "true")
    Pool onlineStore(@Value("${cw.online.url}") String url,
                     @Value("${cw.online.username}") String username,
                     @Value("${cw.online.password}") String password,
                     @Value("${cw.online.pool-size:4}") int size) {
        String target = source + "_online";
        if (!source.matches("cw_[a-z0-9_]{1,36}") || !username.equals(target + "_" + domain)
                || !url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]{1,5}/" + target)
                || password.isBlank() || size < 1 || size > 16)
            throw new IllegalStateException("Invalid local Online pool configuration");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setPoolName("online-" + domain);
        config.setMaximumPoolSize(size);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3000);
        config.setValidationTimeout(1000);
        config.addDataSourceProperty("connectTimeout", "3");
        config.addDataSourceProperty("socketTimeout", "15");
        var pool = new Pool(new HikariDataSource(config));
        try {
            Boolean valid = pool.jdbc().queryForObject("""
                    select current_database()=? and session_user=current_user and current_user=?
                       and not (rolsuper or rolcreatedb or rolcreaterole or rolbypassrls or rolreplication)
                       and (current_schemas(false))[1:2]=array['pg_catalog','online']::name[]
                       and not has_schema_privilege('online','CREATE')
                       and not has_table_privilege('online.cw_online_owner','UPDATE')
                       and has_table_privilege('online.cw_breaker','UPDATE')
                       and (select active and source_db=? from online.cw_online_owner)
                      from pg_roles where rolname=current_user
                    """, Boolean.class, target, username, source);
            if (!Boolean.TRUE.equals(valid)) throw new IllegalStateException("Unexpected Online database or owner");
            return pool;
        } catch (RuntimeException failure) {
            pool.close();
            throw failure;
        }
    }

    static final class Pool implements OnlineStore, AutoCloseable {
        private final HikariDataSource data;
        private final JdbcTemplate jdbc;
        private final TransactionTemplate tx;

        Pool(HikariDataSource data) {
            this.data = data;
            jdbc = new JdbcTemplate(data);
            tx = new TransactionTemplate(new JdbcTransactionManager(data));
        }

        @Override public JdbcTemplate jdbc() { return jdbc; }

        @Override
        public <T> T transaction(Supplier<T> work) {
            return tx.execute(status -> work.get());
        }

        @Override public void close() { data.close(); }
    }
}
