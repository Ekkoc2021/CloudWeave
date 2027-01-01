package io.cloudweave.registry;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

public interface RegistryPort {
    enum Kind {
        MODEL,
        MODEL_POOL,
        POLICY,
        SKILL,
        RETRIEVAL,
        MEMORY,
        QUOTA,
        WORKFLOW,
        GUARD,
        LAUNCH,
        TEMPLATE
    }

    record Change<T>(
            @PositiveOrZero long expectedRevision,
            @NotNull Boolean enabled,
            @NotNull @Valid T config) {}

    record Item<T>(
            String key,
            long revision,
            long head,
            boolean enabled,
            T config,
            Instant createdAt,
            String createdBy) {
        public String ref() {
            return key + "@" + revision;
        }
    }

    <T> Item<T> save(Actor actor, Kind kind, String key, Change<T> change, Class<T> type);
    <T> List<Item<T>> list(Actor actor, Kind kind, Class<T> type);
    <T> T resolve(Actor actor, Kind kind, String ref, Class<T> type);
    <T> Map<String, T> resolveAll(Actor actor, Kind kind, List<String> refs, Class<T> type);
    <T> Item<T> head(String project, Kind kind, Class<T> type);
    UUID epoch(String project);
}
