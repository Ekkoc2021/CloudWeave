package io.cloudweave.catalog;

import io.cloudweave.identity.Actor;

/** Validators must not change the configuration. Failure prevents a pointer switch. */
public interface ReleaseCheck {
    void validate(Actor actor, AgentSpec spec);
}
