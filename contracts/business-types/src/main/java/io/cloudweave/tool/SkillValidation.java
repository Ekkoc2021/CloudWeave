package io.cloudweave.tool;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.identity.Actor;

public interface SkillValidation {
    void verify(Actor actor, String key, AgentSpec spec);
}
