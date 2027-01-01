package io.cloudweave.projection;

import java.util.List;
import java.util.UUID;

/** Only identifiers and access state. No content, identity claims, workflow or control credentials. */
public final class Visibility {
    private Visibility() {}

    public record Sources(String project, long revision, List<UUID> retired, List<UUID> activated) {
        public Sources {
            retired = List.copyOf(retired);
            activated = List.copyOf(activated);
        }
    }
    public record Flow(String project, String key, boolean enabled, long revision) {}
}
