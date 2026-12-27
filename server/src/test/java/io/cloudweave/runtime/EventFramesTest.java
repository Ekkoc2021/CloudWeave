package io.cloudweave.runtime;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

class EventFramesTest {
    @Test
    void inlineIsByteIdenticalAndBounded() {
        var event = new Run.Event(17, "run.completed", "{\"type\":\"run.completed\"}");
        var page = new RunStore.Page(true, List.of(event));
        assertEquals(
                "id: 17\nevent: run.completed\ndata: {\"type\":\"run.completed\"}\n\n",
                new String(EventFrames.inline(page, 1).orElseThrow(), StandardCharsets.UTF_8));
        assertTrue(EventFrames.inline(page, 0).isEmpty());
        assertTrue(EventFrames.inline(new RunStore.Page(false, List.of(event)), 1).isEmpty());
        assertTrue(EventFrames.inline(new RunStore.Page(true, List.of(event, event)), 1).isEmpty());
        var wide = new Run.Event(1, "answer.delta", "中".repeat(6000));
        assertTrue(EventFrames.inline(new RunStore.Page(true, List.of(wide)), 1).isEmpty());
    }
}
