package io.cloudweave.reservation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cw.reservation.role", havingValue = "model")
@Import({ReservationConfiguration.class, ModelBranch.class})
public class ModelReservationsConfig {
    @Bean
    ModelReservations modelReservationService(ModelBudget budget, ReservationStore store) {
        return new ModelReservationService(budget, store);
    }
}
