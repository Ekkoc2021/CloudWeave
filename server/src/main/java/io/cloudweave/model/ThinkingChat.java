package io.cloudweave.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.*;
import java.util.function.*;

/**
 * OpenAI-compatible providers with a separate reasoning_content channel. Preserve the raw delta
 * boundary and round-trip the assistant field on tool continuations. Tool dispatch, billing,
 * approval and answer verification stay in the normal Spring AI execution path.
 */
public final class ThinkingChat {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ParameterizedTypeReference<ServerSentEvent<String>> FRAME =
            new ParameterizedTypeReference<>() {};
    private static final String STATE = "cw.provider.continuation";
    private final ModelProfile profile;
    private final WebClient client;

    ThinkingChat(ModelProfile profile, String url, String key) {
        this.profile = profile;
        this.client =
                WebClient.builder()
                        .baseUrl(url)
                        .defaultHeaders(h -> h.setBearerAuth(key))
                        .filter(ProviderErrors.filter())
                        .build();
    }

    // Only kept in the model conversation of this run, never part of the final answer.
    private record Continuation(String text) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    public static String continuation(AssistantMessage m) {
        return m.getMetadata().get(STATE) instanceof Continuation value ? value.text() : "";
    }

    /** Recreate only the private provider state after a trusted model RPC. */
    static Map<String, Object> continuationState(String text) {
        return Map.of(STATE, new Continuation(text));
    }

    AssistantMessage request(
            List<Message> messages,
            List<ToolCallback> tools,
            Consumer<String> answer,
            Consumer<String> reasoning,
            BiConsumer<Integer, Integer> usage) {
        var output = new Response(!tools.isEmpty());
        client.post()
                .uri("/v1/chat/completions")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(payload(messages, tools))
                .retrieve()
                .bodyToFlux(FRAME)
                .mapNotNull(ServerSentEvent::data)
                .filter(data -> !data.isBlank())
                .takeUntil("[DONE]"::equals)
                .bufferTimeout(16, Duration.ofMillis(120), true)
                .publishOn(Schedulers.boundedElastic(), 4)
                .doOnNext(batch -> output.accept(batch, answer, reasoning, usage))
                .blockLast(Duration.ofSeconds(100));
        return output.finish();
    }

    Map<String, Object> payload(List<Message> messages, List<ToolCallback> tools) {
        var data = new LinkedHashMap<String, Object>();
        data.put("model", profile.model());
        data.put("max_tokens", profile.maxTokens());
        data.put("stream", true);
        data.put("stream_options", Map.of("include_usage", true));
        if (profile.model().startsWith("deepseek-"))
            data.put("thinking", Map.of("type", "enabled"));
        if (profile.temperature() != null) data.put("temperature", profile.temperature());
        var turns = new ArrayList<Object>();
        for (var msg : messages) {
            if (msg instanceof ToolResponseMessage tm) {
                for (var response : tm.getResponses())
                    turns.add(
                            Map.of(
                                    "role",
                                    "tool",
                                    "tool_call_id",
                                    response.id(),
                                    "content",
                                    response.responseData()));
            } else if (msg instanceof AssistantMessage am && am.hasToolCalls()) {
                var calls =
                        am.getToolCalls().stream()
                                .map(
                                        c ->
                                                Map.of(
                                                        "id",
                                                        c.id(),
                                                        "type",
                                                        "function",
                                                        "function",
                                                        Map.of(
                                                                "name",
                                                                c.name(),
                                                                "arguments",
                                                                c.arguments())))
                                .toList();
                turns.add(
                        Map.of(
                                "role",
                                "assistant",
                                "content",
                                Objects.toString(am.getText(), ""),
                                "tool_calls",
                                calls,
                                "reasoning_content",
                                continuation(am)));
            } else {
                turns.add(
                        Map.of("role", msg.getMessageType().getValue(), "content", msg.getText()));
            }
        }
        data.put("messages", turns);
        if (!tools.isEmpty()) {
            var definitions = new ArrayList<Object>();
            for (var tool : tools) {
                var d = tool.getToolDefinition();
                definitions.add(
                        Map.of(
                                "type",
                                "function",
                                "function",
                                Map.of(
                                        "name",
                                        d.name(),
                                        "description",
                                        d.description(),
                                        "parameters",
                                        parse(d.inputSchema()))));
            }
            data.put("tools", definitions);
        }
        return data;
    }

    private static JsonNode parse(String input) {
        try {
            var value = JSON.readTree(input);
            if (value != null && value.isObject()) return value;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // Never propagate raw response bodies to callers or logs.
        }
        throw protocol();
    }

    private static Fault protocol() {
        return new Fault(502, "MODEL_PROTOCOL", "思考模型的流式响应不完整或格式异常");
    }

    private static final class FunctionCall {
        String id = "";
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();

        void append(JsonNode part) {
            if (!"function".equals(part.path("type").asText("function"))) throw protocol();
            String next = part.path("id").asText("");
            if (!next.isEmpty()) {
                if (!id.isEmpty() && !next.equals(id)) throw protocol();
                id = next;
            }
            var fn = part.path("function");
            name.append(fn.path("name").asText(""));
            arguments.append(fn.path("arguments").asText(""));
            if (id.length() > 512 || name.length() > 256 || arguments.length() > 131072)
                throw protocol();
        }

        AssistantMessage.ToolCall finish() {
            if (id.isBlank() || name.isEmpty()) throw protocol();
            parse(arguments.toString());
            return new AssistantMessage.ToolCall(
                    id, "function", name.toString(), arguments.toString());
        }
    }

    static final class Response {
        private final boolean toolsAllowed;
        private final StringBuilder content = new StringBuilder();
        private final StringBuilder thoughts = new StringBuilder();
        private final SortedMap<Integer, FunctionCall> calls = new TreeMap<>();
        private String finishReason;
        private boolean done;

        Response(boolean toolsAllowed) {
            this.toolsAllowed = toolsAllowed;
        }

        void accept(
                List<String> frames,
                Consumer<String> answer,
                Consumer<String> reasoning,
                BiConsumer<Integer, Integer> usage) {
            int start = thoughts.length();
            int offset = content.length();
            for (String frame : frames) {
                if (done) throw protocol();
                if ("[DONE]".equals(frame)) {
                    done = true;
                    continue;
                }
                var body = parse(frame);
                if (body.hasNonNull("error")) throw protocol();
                var bill = body.path("usage");
                if (bill.path("prompt_tokens").canConvertToInt()
                        && bill.path("completion_tokens").canConvertToInt())
                    usage.accept(
                            bill.get("prompt_tokens").intValue(),
                            bill.get("completion_tokens").intValue());
                var choices = body.path("choices");
                if (!choices.isArray() || choices.size() > 1) throw protocol();
                if (choices.isEmpty()) continue;
                var choice = choices.get(0);
                if (choice.path("index").asInt(0) != 0 || finishReason != null) throw protocol();
                var delta = choice.path("delta");
                thoughts.append(delta.path("reasoning_content").asText(""));
                content.append(delta.path("content").asText(""));
                if (thoughts.length() + content.length() > 524288) throw protocol();
                for (var call : delta.path("tool_calls")) {
                    int index = call.path("index").asInt(-1);
                    if (!toolsAllowed || index < 0 || index >= 32) throw protocol();
                    calls.computeIfAbsent(index, k -> new FunctionCall()).append(call);
                }
                finishReason = choice.path("finish_reason").asText(null);
            }
            if (thoughts.length() > start) reasoning.accept(thoughts.substring(start));
            if (content.length() > offset) answer.accept(content.substring(offset));
        }

        AssistantMessage finish() {
            if ("length".equals(finishReason))
                throw new Fault(502, "MODEL_LENGTH", "思考与回答超出模型输出上限，请调整模型的最大输出");
            if (!done || !(calls.isEmpty() ? "stop" : "tool_calls").equals(finishReason))
                throw protocol();
            if (calls.isEmpty() && content.toString().isBlank())
                throw new Fault(502, "EMPTY_RESPONSE", "模型没有返回可用正文");
            var reply = AssistantMessage.builder().content(content.toString());
            if (!calls.isEmpty()) {
                var completed = calls.values().stream().map(FunctionCall::finish).toList();
                if (completed.stream().map(AssistantMessage.ToolCall::id).distinct().count()
                        != calls.size()) throw protocol();
                reply.toolCalls(completed);
                reply.properties(continuationState(thoughts.toString()));
            }
            return reply.build();
        }
    }
}
