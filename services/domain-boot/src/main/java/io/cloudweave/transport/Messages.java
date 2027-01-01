package io.cloudweave.transport;

import io.cloudweave.runtime.Run;
import java.util.UUID;

/** Business commands. Each maps to a single generated Triple operation. */
public final class Messages {
    private Messages() {}

    public record Version(Subject subject, String key, UUID release, boolean admission, String validator) {
        public Version(Subject subject, String key, UUID release) {
            this(subject, key, release, false, null);
        }
    }
    public record Prepare(Subject subject, String key, long revision, Long deploymentVersion) {}
    public record Evaluate(Subject subject, String key, UUID release, UUID job, int position,
                           Run.Input input, boolean judge) {}
    public record Reservation(String project, UUID run, long tokens, String xid) {}
    public record Source(Subject subject, UUID id) {}
    public record Model(Subject subject, String ref, io.cloudweave.model.ModelProfile.Kind kind) {}
    public record Search(Subject subject, String base, String ref, String query,
                         int topK, boolean fallback, UUID run, io.cloudweave.production.LaunchPolicy.Evidence limits,
                         boolean assessment) {
        public Search(Subject subject, String base, String ref, String query, int topK, boolean fallback,
                      UUID run, io.cloudweave.production.LaunchPolicy.Evidence limits) {
            this(subject, base, ref, query, topK, fallback, run, limits, false);
        }
    }
    public record Notice(String project, String user, UUID task, boolean expired) {}
    public record Pending(java.util.List<UUID> ids) {}
    public record Parameters(java.util.Map<String, String> values) {}
    public record Invoke(UUID run, String name, com.fasterxml.jackson.databind.JsonNode args) {}
}
