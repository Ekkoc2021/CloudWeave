package io.cloudweave.assessment;

import io.cloudweave.identity.Actor;
import java.util.UUID;

/** Studio owns draft identity, live generation and rollout state. */
public interface CandidateDirectory {
    record State(long revision, long deploymentVersion, UUID active, UUID candidate, boolean rolling) {}

    State state(Actor actor, String key);
}
