package io.cloudweave.reservation;

import org.apache.seata.core.context.RootContext;

import java.util.UUID;

import static io.cloudweave.reservation.ReservationStore.Key;
import static io.cloudweave.reservation.ReservationStore.State.CONFIRMED;

final class ModelReservationService implements ModelReservations {
    private final ModelBudget budget;
    private final ReservationStore store;

    ModelReservationService(ModelBudget budget, ReservationStore store) {
        this.budget = budget;
        this.store = store;
    }

    @Override
    public boolean prepare(String project, UUID run, long tokens) {
        ReservationStore.validate(project, run);
        if (!RootContext.inGlobalTransaction()) {
            throw new IllegalStateException("Model reservation requires propagated Seata XID");
        }
        return budget.hold(null, project, run.toString(), tokens);
    }

    @Override
    public boolean ready(String project, UUID run, String xid) {
        return store.lookup(new Key(project, run, xid)).map(e -> e.state() == CONFIRMED).orElse(false);
    }

    @Override
    public boolean release(String project, UUID run, String xid) {
        return store.release(new Key(project, run, xid));
    }
}
