package io.cloudweave.model;

import io.cloudweave.common.Fault;
import io.cloudweave.governance.BillingPort;
import io.cloudweave.identity.Actor;

import java.util.UUID;
import java.util.function.*;

/**
 * Client-side framing around a ModelPort operation. The signed billing endpoint owns the
 * reservation, prices and settlement. A callback stays in this JVM, never in a wire payload.
 */
public record MeasuredCall(BillingPort ledger) {
    /** Only an internal attempt observer can attest that the provider operation was never entered. */
    interface AttemptReceipt extends BiConsumer<Integer, Integer> {
        void notSent();
    }

    static void notSent(BiConsumer<Integer, Integer> receipt) {
        if (receipt instanceof AttemptReceipt attempt) attempt.notSent();
    }

    public BillingPort.Reservation book(
            Actor a, UUID run, String origin, ModelProfile p, int input, BillingPort.Reservation prior) {
        return ledger.reserve(
                new BillingPort.Request(
                        a.project(),
                        run,
                        origin,
                        p.provider() + "/" + p.model(),
                        input,
                        p.maxTokens() == null ? 0 : p.maxTokens()),
                prior);
    }

    public static Fault rejection(BillingPort.Reservation r) {
        if ("PRICE_MISSING".equals(r.denial())) return new Fault(409, "PRICE_MISSING", "未配置模型费率");
        return new Fault(429, r.denial(), "调用超过项目分钟或当日预算");
    }

    public <T> T call(BillingPort.Reservation ticket, ModelPort client, Function<ModelPort, T> action) {
        return measure(ticket, receipt -> action.apply(client.observed(receipt)));
    }

    public float[] embed(Actor a, UUID run, String origin, ModelDirectoryPort.Target t, String input) {
        return call(
                book(a, run, origin, t.profile(), TokenCount.count(input), null),
                t.client(),
                c -> c.embed(input));
    }

    public <T> T measure(BillingPort.Reservation ticket, Function<Receipt, T> action) {
        if (ticket.denial() != null) throw rejection(ticket);
        long start = System.nanoTime();
        Receipt receipt = new Receipt(ticket);
        boolean ok = false;
        try {
            T result = action.apply(receipt);
            ok = true;
            return result;
        } finally {
            // On cancellation release the JDBC thread from interruption only for reconciliation.
            boolean interrupted = Thread.interrupted();
            try {
                var totals = receipt.totals;
                long ms = (System.nanoTime() - start) / 1_000_000;
                if (!ok && totals == null && receipt.refused) ledger.cancel(ticket, ms, receipt.proof);
                else ledger.settle(
                        ticket,
                        totals == null ? ticket.request().input() : totals[0],
                        totals == null ? ticket.request().output() : totals[1],
                        totals != null,
                        ok,
                        ms);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    public static final class Receipt implements AttemptReceipt {
        private final BillingPort.Reservation ticket;
        private volatile int[] totals;
        private volatile String proof;
        private volatile boolean refused;

        public Receipt() { this(null); }
        private Receipt(BillingPort.Reservation ticket) { this.ticket = ticket; }
        BillingPort.Reservation ticket() { return ticket; }

        @Override public void notSent() { refused = true; }
        void verified(String proof) {
            this.proof = proof;
            refused = true;
        }

        public void accept(Integer in, Integer out) {
            if (in != null && out != null && in > 0 && out >= 0 && (long) in + out < 100000000)
                totals = new int[] {in, out};
        }
    }
}
