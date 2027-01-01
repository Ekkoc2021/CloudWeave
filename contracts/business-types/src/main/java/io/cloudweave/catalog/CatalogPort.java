package io.cloudweave.catalog;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface CatalogPort {
    record Draft(
            long revision,
            AgentSpec spec,
            UUID activeId,
            long deploymentVersion,
            boolean requiresEvaluation,
            boolean requiresCanary,
            ReleasePolicyPort.CanaryLimits canaryLimits) {}

    record Published(UUID id, AgentSpec spec) {}

    record Release(UUID id, long revision, Instant createdAt, boolean rollbackAllowed) {}

    Draft draft(Actor actor, String key);
    Release stage(Actor actor, String key, long expected);
    Published availableVersion(Actor actor, String key, UUID id);
    Published version(Actor actor, String key, UUID id);
    void validateDelegate(Actor actor, String parent, AgentSpec spec);
}
