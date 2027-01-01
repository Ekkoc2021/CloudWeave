package io.cloudweave.workflow;

import io.cloudweave.identity.Actor;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Read-only, permission-filtered workflow projection for assessment. */
public interface WorkflowsPort {
    View read(Actor actor, UUID id);

    record Brief(
            UUID id,
            String ref,
            String status,
            String cursor,
            long epoch,
            Instant created,
            Instant changed,
            Instant due,
            String failure) {}

    record Stage(
            String id, String kind, String next, String reviewer, String note, boolean report) {}

    record Task(
            UUID runId,
            String node,
            int slot,
            String agent,
            String status,
            String failure,
            long tokens,
            long calls) {}

    record View(
            Brief execution, List<Stage> points, List<Task> tasks, String output, String prompt) {}
}
