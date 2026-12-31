package io.cloudweave.evaluation;

import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.UUID;

final class RegressionContract {
    private RegressionContract() {}

    record Bind(
            @NotNull @PositiveOrZero Long expectedRevision,
            @NotNull Boolean enabled,
            UUID suiteId,
            String judgeKey,
            @Min(5) @Max(1440) Integer maxAgeMinutes) {}

    record Start(
            @NotNull @Positive Long revision,
            @NotNull @PositiveOrZero Long expectedDeploymentVersion,
            @NotNull @Positive Long expectedRevision) {}

    record View(
            long revision,
            boolean enabled,
            boolean owned,
            boolean liveEnabled,
            UUID suiteId,
            String judgeKey,
            int maxAgeMinutes,
            long draftRevision,
            long deploymentVersion,
            String state,
            String reason,
            UUID jobId,
            Instant validUntil,
            boolean passed,
            int completed,
            int total) {}
}
