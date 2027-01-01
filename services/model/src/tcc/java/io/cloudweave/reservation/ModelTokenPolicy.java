package io.cloudweave.reservation;

import java.util.Set;

import static io.cloudweave.reservation.ReservationStore.*;
import static io.cloudweave.reservation.ReservationStore.State.*;

record ModelTokenPolicy(long budget) implements Policy {
    private static final Set<State> CHARGED = Set.of(HELD, CONFIRMED, READY);

    ModelTokenPolicy {
        if (budget < 1) throw new IllegalArgumentException("Expected positive model token budget");
    }

    @Override public String domain() { return "model"; }
    @Override public long units(long tokens) { return tokens > 0 && tokens <= budget ? tokens : 0; }
    @Override public Set<State> countedStates() { return CHARGED; }

    @Override
    public boolean permits(Pool pool, long used, long units) {
        long limit = Math.min(budget, pool.currentLimit().orElse(budget));
        return units <= limit - used;
    }
}
