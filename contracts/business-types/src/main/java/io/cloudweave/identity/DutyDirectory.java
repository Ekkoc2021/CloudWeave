package io.cloudweave.identity;

import java.util.Optional;

/** Eligibility checks receive one currently authorized duty actor, never a roster. */
public interface DutyDirectory {
    Optional<Actor> lookup(String project, String username);
}
