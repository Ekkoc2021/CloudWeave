package io.cloudweave.transport;

import io.cloudweave.runtime.LearningRuns;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The signed action and allow-list distinguish read, cancel and worker authority. */
public final class RunCalls {
    private RunCalls() {}

    public record Learning(Subject subject, String key, UUID release, LearningRuns.Cursor after) {}
    public record Exams(Subject subject, String key, UUID release, Map<UUID, UUID> exams, boolean details) {}
    public record Overlaps(Subject subject, String key, UUID release, List<String> canonical) {}
    public record Item(Subject subject, UUID id) {}
    public record Assessment(Subject subject, String key, UUID release, UUID test, String questions) {}
    public record Submitted(Subject subject, String key, String idem) {}
    public record Active(String project, Set<UUID> ids) {}
}
