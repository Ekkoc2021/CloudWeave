package io.cloudweave.reservation;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Set;

/** Opt-in per JVM. Seata must see the concrete class of exactly one TCC action at startup. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cw.reservation.role")
@Import({RuntimeBranch.class, ModelBranch.class, ReservationConfiguration.RuntimeResources.class})
public class ReservationConfiguration {
    @Bean(destroyMethod = "close")
    ReservationStore reservationStore(Environment env) {
        String role = env.getRequiredProperty("cw.reservation.role");
        long limit = env.getRequiredProperty("cw.reservation.capacity", Long.class);
        if (!Set.of("runtime", "model").contains(role) || limit < 1) {
            throw new IllegalArgumentException("Expected runtime or model role and positive reservation capacity");
        }
        if (!env.getProperty("seata.enabled", Boolean.class, false)
                || env.getProperty("seata.enable-auto-data-source-proxy", Boolean.class, true)) {
            throw new IllegalStateException("TCC requires seata.enabled=true and seata.enable-auto-data-source-proxy=false");
        }
        // Intentionally not a DataSource bean. The host's JdbcTemplate, Flyway and transaction manager stay untouched.
        HikariConfig config = new HikariConfig();
        config.setPoolName("cw-reservation-" + role);
        config.setJdbcUrl(env.getRequiredProperty("cw.reservation.url"));
        config.setUsername(env.getRequiredProperty("cw.reservation.username"));
        config.setPassword(env.getRequiredProperty("cw.reservation.password"));
        config.setMinimumIdle(0);
        config.setMaximumPoolSize(4);
        config.setConnectionTimeout(3000);
        config.addDataSourceProperty("connectTimeout", 3);
        config.addDataSourceProperty("socketTimeout", 10);
        HikariDataSource pool = new HikariDataSource(config);
        try {
            return new ReservationStore(pool, role, limit);
        } catch (RuntimeException failure) {
            pool.close();
            throw failure;
        }
    }

    @Bean
    @ConditionalOnProperty(name = "cw.reservation.role", havingValue = "model")
    ModelReservations modelReservationService(ModelBudget budget, ReservationStore store) {
        return new ModelReservationService(budget, store);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "cw.reservation.role", havingValue = "runtime")
    static class RuntimeResources {
        @Bean
        Admission reservationAdmission(RuntimeSlot slots, ModelReservations remote, ReservationStore store,
                                       Environment env) {
            return new Admission(slots, remote, store,
                    env.getProperty("cw.reservation.ready-timeout-ms", Integer.class, 2000));
        }

        @Bean
        ReservationRecovery reservationRecovery(Admission admission, ReservationStore store, JdbcTemplate primary) {
            return new ReservationRecovery(admission, store, primary);
        }
    }
}
