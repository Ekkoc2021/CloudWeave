package io.cloudweave.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.model.ChatGateway;
import io.cloudweave.skill.SkillLibrary;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

class ChatDispatchTest {
    private final Run run =
            new Run(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "test",
                    UUID.randomUUID(),
                    "running",
                    Instant.now(),
                    null,
                    List.of(),
                    null);
    private final AgentSpec spec =
            new AgentSpec(
                    "demo",
                    "",
                    "hello",
                    AgentSpec.Mode.CHAT,
                    null,
                    1,
                    0,
                    10,
                    List.of(),
                    "",
                    List.of());

    private Execution input(List<String> events, Instant due) {
        var task =
                new Run.Task(
                        run,
                        "project",
                        "client",
                        "user",
                        new Run.Input("query", null, null),
                        due,
                        null);
        return new Execution(
                task, mock(Actor.class), spec, (kind, data) -> events.add(kind + ":" + data));
    }

    private GraphRunner runner(ChatGateway gateway, boolean linear) throws Exception {
        return new GraphRunner(
                List.of(new ChatMode(gateway)), null, null, mock(SkillLibrary.class), linear);
    }

    @Test
    void bothPathsSharePromptsEventsAndOneDecision() throws Exception {
        List<List<String>> results = new ArrayList<>();
        for (boolean linear : List.of(false, true)) {
            var gateway = mock(ChatGateway.class);
            var events = new ArrayList<String>();
            var request = input(events, Instant.now().plusSeconds(60));
            when(gateway.stream(same(request), any()))
                    .thenAnswer(
                            call -> {
                                Consumer<String> sink = call.getArgument(1);
                                sink.accept("response");
                                return "response";
                            });
            runner(gateway, linear).run(request);
            verify(gateway, times(1)).stream(same(request), any());
            assertEquals("response", request.answer);
            assertEquals(
                    List.of("hello", "query"),
                    request.messages.stream().map(m -> m.getText()).toList());
            assertFalse(events.isEmpty());
            results.add(events);
        }
        assertEquals(results.getFirst(), results.getLast());
    }

    @Test
    void deadlineStillStopsDirectChatBeforeModel() throws Exception {
        var gateway = mock(ChatGateway.class);
        var runner = runner(gateway, true);
        var fault =
                assertThrows(
                        Fault.class, () -> runner.run(input(new ArrayList<>(), Instant.EPOCH)));
        assertEquals("TIMEOUT", fault.code);
        verifyNoInteractions(gateway);
    }
}
