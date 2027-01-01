package io.cloudweave.model;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;

import java.util.*;
import java.util.function.Consumer;

public interface ModelPort {
    String stream(List<Message> messages, Consumer<String> delta);

    AssistantMessage decide(List<Message> messages, List<ToolCallback> allowed);

    float[] embed(String input);

    default List<float[]> embedBatch(List<String> inputs) {
        if (inputs.size() != 1)
            throw new io.cloudweave.common.Fault(422, "BATCH_UNSUPPORTED", "模型不支持批量向量");
        return List.of(embed(inputs.getFirst()));
    }

    String embeddingModel();

    /** Only trusted task execution marks a lower-priority call. The default keeps legacy clients unchanged. */
    default ModelPort forAssessment() { return this; }

    /** Per-attempt observer. Never install mutable listeners on cached model clients. */
    default ModelPort withThinking(Consumer<String> observer) {
        return this;
    }

    /** A fresh observer for this attempt only. Providers without usage keep the estimate. */
    default ModelPort observed(java.util.function.BiConsumer<Integer, Integer> usage) {
        return this;
    }
}
