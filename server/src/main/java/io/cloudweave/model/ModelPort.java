package io.cloudweave.model;

import java.util.*;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;

public interface ModelPort {
    String stream(List<Message> messages, Consumer<String> delta);
    AssistantMessage decide(List<Message> messages,List<ToolCallback> allowed);
    float[] embed(String input);
    String embeddingModel();
}
