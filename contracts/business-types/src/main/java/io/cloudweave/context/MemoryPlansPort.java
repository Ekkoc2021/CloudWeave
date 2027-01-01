package io.cloudweave.context;

import io.cloudweave.identity.Actor;
import io.cloudweave.catalog.AgentSpec;

public interface MemoryPlansPort {
    MemoryProfile resolve(Actor actor, AgentSpec spec);
}
