package io.cloudweave.identity;

import java.time.Instant;
import java.util.UUID;

/** IAM checks live grants. No client may reconstruct rights from the subject alone. */
public interface Identities {
    String REVIEW_ONLY = "REVIEW_ONLY";

    Actor resolve(String project, String client, String user, Instant until);

    void fresh(Actor actor);

    void bind(Actor actor, UUID run, UUID release);
}
