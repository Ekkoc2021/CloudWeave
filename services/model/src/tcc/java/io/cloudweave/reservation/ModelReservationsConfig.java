package io.cloudweave.reservation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cw.reservation.role", havingValue = "model")
@Import({ReservationConfiguration.class, ModelBranch.class})
public class ModelReservationsConfig {
    @Bean
    ModelTokenPolicy modelTokenPolicy(Environment env) {
        return new ModelTokenPolicy(env.getRequiredProperty("cw.reservation.capacity", Long.class));
    }

    @Bean
    ModelReservations modelReservationService(ModelBudget budget, ReservationStore store) {
        return new ModelReservationService(budget, store);
    }
}
