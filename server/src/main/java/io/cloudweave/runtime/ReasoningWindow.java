package io.cloudweave.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.common.Json;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;

/**
 * Persist the SSE cursor, never the provider's reasoning text. Only the authorized reader of the
 * same run may hydrate its markers. Cold replicas and expired windows replay the marker so clients
 * can still resume the answer without gaps.
 */
@Component
final class ReasoningWindow {
    static final String KIND = "reasoning.delta";
    private static final int MAX_PARTS = 4096;
    private static final int MAX_CHARS = 4096;
    private final LinkedHashMap<UUID, Part> parts = new LinkedHashMap<>();
    private final Json json;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    ReasoningWindow(Json json) {
        this(json, Clock.systemUTC());
    }

    ReasoningWindow(Json json, Clock clock) {
        this.json = json;
        this.clock = clock;
    }

    private record Part(UUID run, String text, Instant expires) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    synchronized Map<String, ?> remember(UUID run, Map<String, ?> data) {
        String text = (String) data.get("text");
        UUID id = UUID.randomUUID();
        int end = Math.min(text.length(), MAX_CHARS);
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        if (parts.size() >= MAX_PARTS) parts.pollFirstEntry();
        parts.put(id, new Part(run, text.substring(0, end), clock.instant().plusSeconds(120)));
        return Map.of("step", data.get("step"), "part", id, "truncated", end < text.length());
    }

    @Scheduled(fixedDelay = 15000)
    synchronized void expire() {
        Instant now = clock.instant();
        parts.values().removeIf(part -> !now.isBefore(part.expires()));
    }

    private synchronized Part get(UUID key) {
        return parts.get(key);
    }

    Run.Event hydrate(UUID run, Run.Event event) {
        var data = json.read(event.data(), ObjectNode.class);
        var part = get(UUID.fromString(data.path("part").asText()));
        if (part == null || !part.run().equals(run) || !clock.instant().isBefore(part.expires()))
            return event;
        data.put("text", part.text());
        return new Run.Event(event.seq(), event.kind(), json.write(data));
    }
}
