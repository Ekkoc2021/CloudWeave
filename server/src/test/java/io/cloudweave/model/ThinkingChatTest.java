package io.cloudweave.model;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;

import java.util.*;

class ThinkingChatTest {
    private static final String END = "[DONE]";
    private static final String STOP =
            """
            {"choices":[{"delta":{},"finish_reason":"stop"}]}
            """;

    private static String delta(String json) {
        return "{\"choices\":[{\"index\":0,\"delta\":%s}]}".formatted(json);
    }

    @Test
    void reasoningPreventsReplayWithoutReleasingShortAnswer() {
        var output = new ArrayList<String>();
        var emitted = new java.util.concurrent.atomic.AtomicBoolean(true);
        var gate = ChatGateway.answerGate(3, emitted, output::add);
        gate.accept(" 甲");
        gate.accept("乙");
        assertThat(output).isEmpty();
        gate.accept("丙");
        gate.accept("丁");
        assertThat(output).containsExactly(" 甲乙丙", "丁");
    }

    @Test
    void isolatedChannelsAcrossBatchesAndUsageOnlyTail() {
        var result = new ThinkingChat.Response(false);
        var notes = new ArrayList<String>();
        var text = new ArrayList<String>();
        var bill = new ArrayList<Integer>();
        result.accept(
                List.of(delta("{\"reasoning_content\":\"A\"}")),
                text::add,
                notes::add,
                (i, o) -> fail());
        assertThat(text).isEmpty();
        assertThat(notes).containsExactly("A");
        result.accept(
                List.of(
                        delta("{\"reasoning_content\":\"B\",\"content\":\"C\"}"),
                        STOP,
                        "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}",
                        END),
                text::add,
                notes::add,
                (i, o) -> bill.add(i + o));
        assertThat(notes).containsExactly("A", "B");
        assertThat(text).containsExactly("C");
        assertThat(result.finish().getText()).isEqualTo("C");
        assertThat(ThinkingChat.continuation(result.finish())).isEmpty();
        assertThat(bill).containsExactly(15);
    }

    @Test
    void splitCallsReassembleAndRetainOnlyThisToolContinuation() {
        var result = new ThinkingChat.Response(true);
        result.accept(
                List.of(
                        delta(
                                """
{"reasoning_content":"AB","tool_calls":[{"index":0,"id":"id1","function":{"name":"read","arguments":"{"}}]}
"""),
                        delta(
                                """
                                {"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}
                                """),
                        "{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}",
                        END),
                answer -> fail(),
                s -> {},
                (i, o) -> fail());
        var reply = result.finish();
        assertThat(reply.getToolCalls().getFirst().arguments()).isEqualTo("{}");
        assertThat(ThinkingChat.continuation(reply)).isEqualTo("AB");
        var p =
                new ModelProfile(
                        "x",
                        ModelProfile.Kind.CHAT,
                        "chat",
                        "deepseek-v4-flash",
                        null,
                        2048,
                        true,
                        true,
                        true);
        var client = new ThinkingChat(p, "https://example.invalid", "local-test");
        var next =
                client.payload(
                        List.of(
                                new UserMessage("test"),
                                reply,
                                ToolResponseMessage.builder()
                                        .responses(
                                                List.of(
                                                        new ToolResponseMessage.ToolResponse(
                                                                "id1", "read", "ok")))
                                        .build()),
                        List.of());
        assertThat(next.get("thinking")).isEqualTo(Map.of("type", "enabled"));
        var turns = (List<?>) next.get("messages");
        assertThat(((Map<?, ?>) turns.get(1)).get("reasoning_content")).isEqualTo("AB");
        assertThat(((Map<?, ?>) turns.get(2)).get("tool_call_id")).isEqualTo("id1");
        assertThat(((Map<?, ?>) turns.get(0)).get("reasoning_content")).isNull();
    }

    @Test
    void ignoresUnrelatedFieldsAndNeverPromotesNotesToAnswer() {
        var result = new ThinkingChat.Response(false);
        result.accept(
                List.of(delta("{\"reasoning\":\"ignore\"}"), STOP, END),
                a -> fail(),
                s -> fail(),
                (i, o) -> fail());
        assertThatThrownBy(result::finish).isInstanceOf(Fault.class);
        var partial = new ThinkingChat.Response(false);
        partial.accept(
                List.of(delta("{\"content\":\"C\"}"), STOP),
                a -> {},
                s -> fail(),
                (i, o) -> fail());
        assertThatThrownBy(partial::finish).isInstanceOf(Fault.class);
    }

    @Test
    void profilesRequireStreamingChatAndExistingOnesStayOptedOut() {
        var old = new ModelProfile("x", ModelProfile.Kind.CHAT, "chat", "x", null, 256, true, true);
        assertThat(old.thinking()).isFalse();
        assertThatThrownBy(
                        () ->
                                new ModelProfile(
                                                "x",
                                                ModelProfile.Kind.CHAT,
                                                "chat",
                                                "x",
                                                null,
                                                256,
                                                true,
                                                false,
                                                true)
                                        .check())
                .isInstanceOf(Fault.class);
        assertThatThrownBy(
                        () ->
                                new ModelProfile(
                                                "x",
                                                ModelProfile.Kind.EMBEDDING,
                                                "embed",
                                                "x",
                                                null,
                                                null,
                                                false,
                                                true,
                                                true)
                                        .check())
                .isInstanceOf(Fault.class);
    }
}
