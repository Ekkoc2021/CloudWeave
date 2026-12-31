package io.cloudweave.reservation;

import org.apache.seata.core.context.RootContext;
import org.apache.seata.rm.tcc.api.BusinessActionContext;

import java.util.UUID;

import static io.cloudweave.reservation.ReservationStore.Key;

public abstract class ReservationBranch {
    private final ReservationStore store;

    ReservationBranch(ReservationStore store) {
        this.store = store;
    }

    boolean reserve(BusinessActionContext context, String project, String run, long tokens, long units) {
        if (context == null || context.getBranchId() <= 0 || context.getXid() == null
                || !context.getXid().equals(RootContext.getXID())) {
            throw new IllegalStateException("Reservation requires a registered Seata branch and matching XID");
        }
        return store.hold(new Key(project, UUID.fromString(run), context.getXid()),
                context.getBranchId(), tokens, units);
    }

    public boolean confirm(BusinessActionContext context) {
        return store.confirm(key(context));
    }

    public boolean cancel(BusinessActionContext context) {
        return store.cancel(key(context), context.getBranchId());
    }

    private Key key(BusinessActionContext context) {
        return new Key(context.getActionContext("project", String.class),
                UUID.fromString(context.getActionContext("run", String.class)), context.getXid());
    }
}
