package io.cloudweave.model;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;

import java.util.*;
import java.util.function.Consumer;

public interface ModelPort {
    String stream(List<Message> messages, Consumer<String> delta);

    AssistantMessage decide(List<Message> messages, List<ToolCallback> allowed);

    float[] embed(String input);

    String embeddingModel();
}
