package io.cloudweave.knowledge;

import io.cloudweave.governance.BillingPort;
import io.cloudweave.identity.Actor;
import io.cloudweave.model.*;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.*;

@Component
public final class RetrievalMeter {
    private final MeasuredCall client;
    private final BillingPort ledger;

    public RetrievalMeter(BillingPort ledger) {
        this.ledger = ledger;
        this.client = new MeasuredCall(ledger);
    }

    public float[] embed(Actor actor, UUID run, String origin, ModelDirectoryPort.Target target, String text) {
        return client.embed(actor, run, origin, target, text);
    }

    public <T> T rank(
            Actor a,
            UUID run,
            String model,
            String query,
            List<String> docs,
            Supplier<T> action,
            ToIntFunction<T> tokens) {
        int input = docs.stream().mapToInt(x -> TokenCount.count(x) + TokenCount.count(query) + 4).sum();
        var ticket =
                ledger.reserve(
                        new BillingPort.Request(a.project(), run, "RERANK", model, input, 0), null);
        return client.measure(
                ticket,
                receipt -> {
                    T result = action.get();
                    receipt.accept(tokens.applyAsInt(result), 0);
                    return result;
                });
    }

}
