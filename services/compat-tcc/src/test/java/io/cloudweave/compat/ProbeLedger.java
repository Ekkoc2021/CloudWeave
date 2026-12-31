package io.cloudweave.compat;

import org.apache.seata.rm.tcc.api.BusinessActionContext;
import org.apache.seata.rm.tcc.api.BusinessActionContextParameter;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Synthetic, per-process business state for the wire test. It cannot survive a process restart. */
final class ProbeLedger {
    enum State { HELD, CONFIRMED, CANCELLED }

    record Entry(String xid, int amount, State state) {}

    private final Map<String, Entry> reservations = new HashMap<>();

    synchronized Entry find(String resource) {
        return reservations.get(resource);
    }

    synchronized boolean tryHold(String resource, String xid, int amount) {
        Objects.requireNonNull(xid);
        var current = find(resource);
        if (current != null) {
            return current.xid().equals(xid) && current.amount() == amount && current.state() != State.CANCELLED;
        }
        if (amount <= 0 || amount > 100) return false;
        reservations.put(resource, new Entry(xid, amount, State.HELD));
        return true;
    }

    synchronized boolean decide(String resource, String xid, State decision) {
        if (decision == State.HELD || xid == null) return false;
        var current = find(resource);
        if (current == null) {
            if (decision != State.CANCELLED) return false;
            reservations.put(resource, new Entry(xid, 0, State.CANCELLED));
            return true;
        }
        // A rejected retry receives Cancel for its own XID. Keep the original hold intact.
        if (!current.xid().equals(xid)) return decision == State.CANCELLED;
        if (current.state() == decision) return true;
        if (current.state() != State.HELD) return false;
        reservations.put(resource, new Entry(xid, current.amount(), decision));
        return true;
    }

    static class Action implements ReservationAction {
        private final ProbeLedger ledger;

        Action(ProbeLedger ledger) {
            this.ledger = ledger;
        }

        // Both the interface and the target need parameter metadata with the Seata 2.7.0 proxy.
        @Override
        public boolean hold(BusinessActionContext context,
                            @BusinessActionContextParameter("resource") String resource,
                            int amount) {
            if (context == null || context.getBranchId() <= 0) {
                throw new IllegalStateException("No registered TCC branch");
            }
            return ledger.tryHold(resource, context.getXid(), amount);
        }

        @Override
        public boolean confirm(BusinessActionContext context) {
            return decide(context, State.CONFIRMED);
        }

        @Override
        public boolean cancel(BusinessActionContext context) {
            return decide(context, State.CANCELLED);
        }

        private boolean decide(BusinessActionContext context, State state) {
            String resource = context.getActionContext("resource", String.class);
            return resource != null && !resource.isBlank() && ledger.decide(resource, context.getXid(), state);
        }
    }
}
