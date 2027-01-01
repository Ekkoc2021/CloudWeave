package io.cloudweave.model;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.function.*;

/** Per-call binding. Never attach an Actor, a receipt or a stream to a shared model client. */
record PooledModel(PoolRouter router, PoolRouter.Request request, boolean assessment,
                   BiConsumer<Integer, Integer> receipt, Consumer<String> reasoning) implements ModelPort {

    @Override public ModelPort forAssessment() {
        return new PooledModel(router, request, true, receipt, reasoning);
    }

    @Override public ModelPort observed(BiConsumer<Integer, Integer> observer) {
        return new PooledModel(router, request, assessment, observer, reasoning);
    }

    @Override public ModelPort withThinking(Consumer<String> observer) {
        return new PooledModel(router, request, assessment, receipt, observer);
    }

    @Override public String embeddingModel() { return request.profile().model(); }

    @Override public float[] embed(String input) { return embedBatch(List.of(input)).getFirst(); }

    @Override public List<float[]> embedBatch(List<String> inputs) {
        int estimate = Math.max(1, inputs.stream().mapToInt(TokenCount::count).reduce(0, Math::addExact));
        return router.invoke(request, estimate, assessment, receipt, (client, lease, attempt) -> client.embedBatch(inputs));
    }

    private ModelPort bind(ModelPort client, ProviderPermits.Lease lease) {
        if (reasoning == null) return client;
        return client.withThinking(value -> {
            lease.check();
            reasoning.accept(value);
        });
    }

    private int estimate(List<Message> messages, List<ToolCallback> tools) {
        return Math.addExact(TokenCount.estimate(messages, tools), request.profile().maxTokens());
    }

    @Override public String stream(List<Message> messages, Consumer<String> delta) {
        return router.invoke(request, estimate(messages, List.of()), assessment, receipt,
                (client, lease, attempt) -> bind(client, lease).stream(messages, part -> {
                    lease.check();
                    attempt.firstAnswer();
                    delta.accept(part);
                }));
    }

    @Override public AssistantMessage decide(List<Message> messages, List<ToolCallback> allowed) {
        return router.invoke(request, estimate(messages, allowed), assessment, receipt,
                (client, lease, attempt) -> bind(client, lease).decide(messages, allowed));
    }

    @Override public String toString() { return "PooledModel[redacted]"; }
}
