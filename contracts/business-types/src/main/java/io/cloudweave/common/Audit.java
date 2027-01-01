package io.cloudweave.common;

import io.cloudweave.identity.Actor;

/** Append-only audit event. Delivery, deduplication and storage are behind this port. */
public interface Audit {
    void record(Actor actor, String action, String target);
}
