package io.cloudweave.reservation;

import java.util.Set;

import static io.cloudweave.reservation.ReservationStore.*;
import static io.cloudweave.reservation.ReservationStore.State.*;

record RuntimeSlotPolicy(long slots) implements Policy {
    private static final Set<State> OCCUPIED = Set.of(HELD, CONFIRMED, READY);

    RuntimeSlotPolicy {
        if (slots < 1) throw new IllegalArgumentException("Expected positive runtime slot count");
    }

    @Override public String domain() { return "runtime"; }
    @Override public long units(long tokens) { return tokens > 0 ? 1 : 0; }
    @Override public Set<State> countedStates() { return OCCUPIED; }

    @Override
    public boolean permits(Pool pool, long used, long units) {
        return used < slots && used < pool.currentLimit().orElse(slots);
    }
}
