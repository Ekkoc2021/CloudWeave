package io.cloudweave.reservation;

import org.apache.seata.core.context.RootContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.OffsetDateTime;
import java.util.UUID;

import static io.cloudweave.reservation.ReservationStore.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReservationTest {
    @Test
    void runtimeCountsOneSlotPerRunAndHonorsTemporaryFreezesUntilTheDatabaseDeadline() {
        var slots = new RuntimeSlotPolicy(2);
        var now = OffsetDateTime.parse("2026-12-27T00:00:00Z");
        assertThat(slots.units(Long.MAX_VALUE)).isEqualTo(1);
        assertThat(slots.units(0)).isZero();
        assertThat(slots.countedStates()).containsExactlyInAnyOrder(HELD, CONFIRMED, READY);
        assertThat(slots.permits(new ReservationStore.Pool(0L, now.plusSeconds(1), now), 0, 1)).isFalse();
        assertThat(slots.permits(new ReservationStore.Pool(0L, now, now), 1, 1)).isTrue();
        assertThat(slots.permits(new ReservationStore.Pool(3L, null, now), 2, 1)).isFalse();
        assertThatThrownBy(() -> new RuntimeSlotPolicy(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void modelChargesTheWholeTokenBatchWithoutOverflowingTheRemainingBudget() {
        var budget = new ModelTokenPolicy(Long.MAX_VALUE);
        var pool = new ReservationStore.Pool(null, null, OffsetDateTime.parse("2026-12-27T00:00:00Z"));
        assertThat(budget.units(8)).isEqualTo(8);
        assertThat(budget.units(-1)).isZero();
        assertThat(new ModelTokenPolicy(7).units(8)).isZero();
        assertThat(budget.countedStates()).containsExactlyInAnyOrder(HELD, CONFIRMED, READY);
        assertThat(budget.permits(pool, Long.MAX_VALUE - 8, 8)).isTrue();
        assertThat(budget.permits(pool, Long.MAX_VALUE - 7, 8)).isFalse();
        assertThatThrownBy(() -> new ModelTokenPolicy(0)).isInstanceOf(IllegalArgumentException.class);
    }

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
