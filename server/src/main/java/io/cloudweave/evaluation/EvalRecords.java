package io.cloudweave.evaluation;

import io.cloudweave.evaluation.EvalModel.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

final class EvalRecords {
    private EvalRecords() {}

    record Suite(
            UUID id,
            String key,
            String name,
            int revision,
            List<Question> questions,
            Policy policy,
            Instant createdAt) {}

    record Job(
            UUID id,
            String name,
            UUID suiteId,
            String mode,
            String agentKey,
            UUID releaseId,
            String judgeKey,
            UUID judgeReleaseId,
            String status,
            int done,
            int total,
            int priority,
            Instant createdAt,
            Instant finishedAt,
            String error) {
        boolean live() {
            return "LIVE".equals(mode);
        }

        boolean complete() {
            return "COMPLETED".equals(status);
        }
    }

    record Decision(UUID baseline, String decision, String note) {}

    record Review(UUID baseline, String decision, String note, Instant createdAt) {}

    record Detail(Job job, List<Sample> samples, EvalReports.Report report, List<Review> reviews) {}

    record Cursor(UUID id, long generation) {}

    record Work(
            Job job,
            String project,
            String client,
            String actor,
            Instant until,
            UUID target,
            UUID judge,
            long generation,
            long spent) {}
}
