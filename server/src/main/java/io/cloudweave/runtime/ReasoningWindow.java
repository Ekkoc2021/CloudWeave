package io.cloudweave.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.common.Json;
import io.cloudweave.runtime.ReasoningEnvelope.Part;
import jakarta.annotation.PostConstruct;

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
    private final ReasoningRelay relay;
    private final LinkedHashMap<UUID, Part> parts = new LinkedHashMap<>();
    private final Json json;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    ReasoningWindow(Json json, ReasoningRelay relay) {
        this.json = json;
        this.clock = Clock.systemUTC();
        this.relay = relay;
    }

    ReasoningWindow(Json json, Clock clock) {
        this.json = json;
        this.clock = clock;
        this.relay = null;
    }

    @PostConstruct
    void subscribe() {
        if (relay != null) relay.start(this::accept);
    }

    synchronized void accept(Part part) {
        if (parts.containsKey(part.id()) || !clock.instant().isBefore(part.expires())) return;
        if (parts.size() >= MAX_PARTS) parts.pollFirstEntry();
        parts.put(part.id(), part);
        notifyAll();
    }

    Map<String, ?> remember(UUID run, Map<String, ?> data) {
        String text = (String) data.get("text");
        UUID id = UUID.randomUUID();
        int end = Math.min(text.length(), ReasoningEnvelope.CHARS);
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        var part = new Part(run, id, clock.instant().plusSeconds(ReasoningEnvelope.SECONDS), text.substring(0, end));
        accept(part);
        if (relay != null) relay.publish(part);
        return Map.of("step", data.get("step"), "part", id, "truncated", end < text.length());
    }

    @Scheduled(fixedDelay = 15000)
    synchronized void expire() {
        Instant now = clock.instant();
        parts.values().removeIf(part -> !now.isBefore(part.expires()));
    }

    // The database marker may overtake Redis delivery. One shared wait budget per page,
    // including a cold replay with thousands of missing markers.
    long deadline() {
        return relay != null && relay.receives() ? System.nanoTime() + 40_000_000L : 0L;
    }

    private synchronized Part get(UUID key, long deadline) {
        while (deadline != 0 && !parts.containsKey(key)) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try {
                java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return parts.get(key);
    }

    Run.Event hydrate(UUID run, Run.Event event) {
        return hydrate(run, event, 0);
    }

    Run.Event hydrate(UUID run, Run.Event event, long deadline) {
        var data = json.read(event.data(), ObjectNode.class);
        var part = get(UUID.fromString(data.path("part").asText()), deadline);
        if (part == null || !part.run().equals(run) || !clock.instant().isBefore(part.expires()))
            return event;
        data.put("text", part.text());
        return new Run.Event(event.seq(), event.kind(), json.write(data));
    }
}
