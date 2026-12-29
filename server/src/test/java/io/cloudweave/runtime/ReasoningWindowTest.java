package io.cloudweave.runtime;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Json;

import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

class ReasoningWindowTest {
    @Test
    void onlyMatchingLiveWindowCanHydrateTheMarker() {
        Clock time = mock(Clock.class);
        when(time.instant()).thenReturn(Instant.EPOCH);
        var json = new Json(new ObjectMapper());
        var cache = new ReasoningWindow(json, time);
        var id = UUID.randomUUID();
        var fields = cache.remember(id, Map.of("step", 2, "text", "fixture-only"));
        var event = new Run.Event(9, ReasoningWindow.KIND, json.write(fields));
        assertThat(event.data()).doesNotContain("fixture-only", "text");
        assertThat(cache.hydrate(id, event).data()).contains("fixture-only");
        assertThat(cache.hydrate(UUID.randomUUID(), event)).isSameAs(event);
        when(time.instant()).thenReturn(Instant.EPOCH.plusSeconds(120));
        assertThat(cache.hydrate(id, event)).isSameAs(event);
        cache.expire();
        assertThat(cache.hydrate(id, event)).isSameAs(event);
    }
}
