package io.cloudweave.reservation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cw.reservation.role", havingValue = "runtime")
@Import({ReservationConfiguration.class, RuntimeBranch.class})
public class RuntimeReservationsConfig {
    @Bean
    RuntimeSlotPolicy runtimeSlotPolicy(Environment env) {
        return new RuntimeSlotPolicy(env.getRequiredProperty("cw.reservation.capacity", Long.class));
    }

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
