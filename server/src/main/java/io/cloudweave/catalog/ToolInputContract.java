package io.cloudweave.catalog;

import io.cloudweave.identity.Actor;

import java.util.Map;

/** Published input contract, derived from the project's registered tool bindings. */
public interface ToolInputContract {
    Map<String, String> parameters(Actor actor);

    void verify(Actor actor, String key, AgentSpec spec);

    void validateInputs(Actor actor, AgentSpec spec, Map<String, String> inputs);
}
