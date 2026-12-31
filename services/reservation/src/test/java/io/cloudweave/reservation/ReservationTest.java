package io.cloudweave.reservation;

import org.apache.seata.core.context.RootContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReservationTest {
    @Test
    void noRoleDoesNotCreateAPoolOrRegisterAnAction() {
        try (var context = new AnnotationConfigApplicationContext(ReservationConfiguration.class)) {
            assertThat(context.getBeansOfType(ReservationStore.class)).isEmpty();
            assertThat(context.getBeansOfType(ReservationBranch.class)).isEmpty();
            assertThat(context.getBeansOfType(Admission.class)).isEmpty();
            assertThat(context.getBeansOfType(ModelReservations.class)).isEmpty();
        }
    }

    @Test
    void modelCannotReserveOutsideAGlobalTransaction() {
        assertThat(RootContext.inGlobalTransaction()).isFalse();
        var service = new ModelReservationService(null, null);
        assertThatThrownBy(() -> service.prepare("line", UUID.randomUUID(), 1))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("XID");
    }

    @Test
    void invalidKeysAreRejectedBeforeAnyStorageOrNetworkAccess() {
        UUID run = UUID.randomUUID();
        assertThatThrownBy(() -> new ReservationStore.Key(" ", run, "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReservationStore.Key("p", null, "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReservationStore.Key("p", run, "")).isInstanceOf(IllegalArgumentException.class);
    }
}
