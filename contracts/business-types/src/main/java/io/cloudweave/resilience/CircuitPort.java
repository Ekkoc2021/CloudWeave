package io.cloudweave.resilience;

import java.time.Instant;
import java.util.*;

public interface CircuitPort {
    public record Key(String project, String policy, String provider, String model) {}

    public record Permit(Key key, long generation, boolean probe) {}

    public record State(
            String policy,
            String provider,
            String model,
            int failures,
            Instant openUntil,
            boolean probing) {}

    Optional<Permit> acquire(Key key);
    void abandon(Permit permit);
    void finish(Permit permit, boolean failed, int threshold, int cooldownSeconds);
    List<State> list(String project);

    default void finish(Permit permit, boolean failed, ResiliencePolicy policy) {
        finish(permit, failed, policy.threshold(), policy.cooldownSeconds());
    }

    record Lease(Permit permit) {}
    record Completion(Permit permit, boolean failed, int threshold, int cooldownSeconds) {}
}
