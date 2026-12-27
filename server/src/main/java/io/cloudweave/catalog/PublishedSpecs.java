package io.cloudweave.catalog;

import io.cloudweave.common.Json;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Bounded decode memo for immutable published specs only. Every read still fetches the active
 * release and checks access, knowledge, templates and tools. A slot collision is just a miss.
 */
final class PublishedSpecs {
    private record Decoded(UUID release, String body, AgentSpec spec) {}

    private final AtomicReferenceArray<Decoded> slots = new AtomicReferenceArray<>(256);
    private final Json json;

    PublishedSpecs(Json json) {
        this.json = json;
    }

    AgentSpec decode(UUID release, String body) {
        int slot = Math.floorMod(release.hashCode(), slots.length());
        var cached = slots.get(slot);
        if (cached != null && cached.release.equals(release) && cached.body.equals(body))
            return cached.spec;
        var spec = json.read(body, AgentSpec.class);
        if (body.length() <= 24576) slots.set(slot, new Decoded(release, body, spec));
        return spec;
    }
}
