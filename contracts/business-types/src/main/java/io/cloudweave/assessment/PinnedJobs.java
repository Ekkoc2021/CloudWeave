package io.cloudweave.assessment;

import io.cloudweave.identity.Actor;
import java.util.UUID;

/** An unpublished release is visible solely to its own live evaluation's administrator. */
public interface PinnedJobs {
    boolean owns(Actor actor, String key, UUID release);
}
