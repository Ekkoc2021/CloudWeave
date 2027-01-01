package io.cloudweave.governance;

import io.cloudweave.model.*;
import io.cloudweave.identity.Actor;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;

@Component
public final class ExecutionMeter {
    private final MeasuredCall client;

    public ExecutionMeter(BillingPort billing) {
        this.client = new MeasuredCall(billing);
    }

    public BillingPort.Reservation book(Actor actor, UUID run, String origin, ModelProfile model,
                                       int input, BillingPort.Reservation previous) {
        return client.book(actor, run, origin, model, input, previous);
    }

    public <T> T call(BillingPort.Reservation ticket, ModelPort model, Function<ModelPort,T> action) {
        return client.call(ticket, model, action);
    }

    public float[] embed(Actor actor, UUID run, String origin, ModelDirectoryPort.Target target, String text) {
        return client.embed(actor, run, origin, target, text);
    }

    public List<float[]> embedBatch(
            Actor actor, UUID run, String origin, ModelDirectoryPort.Target t, List<String> texts) {
        int tokens = texts.stream().mapToInt(TokenCount::count).sum();
        return client.call(
                book(actor, run, origin, t.profile(), tokens, null),
                t.client(),
                c -> c.embedBatch(texts));
    }

}
