package io.cloudweave.assessment;

import io.cloudweave.identity.Actor;
import java.util.UUID;

/** Studio supplies only identities. Evaluation verifies every decision and threshold. */
public interface AdmissionEvidence {
    record Request(UUID stable, UUID plan, UUID baseline, UUID candidate, UUID suite, UUID tested) {}

    void requirePass(Actor actor, Request request);
}
