package io.cloudweave.evaluation;

import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Caller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/admin/agents/{key}/regression")
class RegressionApi {
    private final RegressionGate gate;

    RegressionApi(RegressionGate gate) {
        this.gate = gate;
    }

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

    @GetMapping
    View inspect(@Caller Actor actor, @PathVariable String key) {
        return gate.inspect(actor, key);
    }

    @PutMapping
    View bind(@Caller Actor actor, @PathVariable String key, @Valid @RequestBody Bind input) {
        return gate.bind(actor, key, input);
    }

    @PostMapping("/run")
    View start(@Caller Actor actor, @PathVariable String key, @Valid @RequestBody Start input) {
        return gate.start(actor, key, input);
    }
}
