package io.cloudweave.resilience;

import io.cloudweave.identity.Actor;
import java.time.Instant;
import java.util.*;

public interface AttemptLog {
    public record Entry(
            UUID runId,
            String agent,
            String policy,
            String model,
            int attempt,
            String outcome,
            long durationMs,
            Instant at) {}


    List<Entry> recent(Actor actor, UUID runId);
}
