package io.cloudweave.assessment;

import io.cloudweave.identity.Actor;
import java.util.UUID;

/** Project-wide admission count. The retry id excludes only the requesting owner's same job. */
public interface ActiveProbes {
    int inFlight(Actor actor, UUID retry);
}
