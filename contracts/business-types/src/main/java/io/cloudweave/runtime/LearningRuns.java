package io.cloudweave.runtime;

import io.cloudweave.identity.Actor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Runtime is authoritative for eligible training sources and management-authored exam responses. */
public interface LearningRuns {
    int PAGE = 512;
    int MAX_SOURCES = 2000;
    int MAX_EXAMS = 100;

    record Cursor(Instant finished, UUID id) {}
    record Sample(UUID id, String path, String actor, Instant finished) {
        public Cursor cursor() {
            return new Cursor(finished, id);
        }
    }

    record Result(UUID run, String status, String[] predictions, String[] questions) {}
    record Learned(String agent, UUID release, String path) {}

    List<Sample> recent(Actor actor, String key, UUID release, Cursor after);

    List<Result> results(Actor actor, String key, UUID release, Map<UUID, UUID> exams, boolean details);

    boolean overlaps(Actor actor, String key, UUID release, List<String> canonical);

    Learned learned(Actor actor, UUID run);
}
