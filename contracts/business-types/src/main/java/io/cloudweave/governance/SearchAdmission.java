package io.cloudweave.governance;

import io.cloudweave.identity.Actor;
import java.util.UUID;

/** Knowledge acquires a bounded Runtime search lease. Only its holder may release the lease. */
public interface SearchAdmission {
    UUID acquire(Actor actor);
    void release(Actor actor, UUID lease);

}
