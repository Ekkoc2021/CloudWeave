package io.cloudweave.catalog;

import io.cloudweave.identity.Actor;

import java.util.List;
import java.util.Map;

/** Published input contract, derived from the project's registered tool bindings. */
public interface ToolInputContract {
    List<String> requiredInputs(Actor actor, List<String> requiredTools);

    void validateInputs(Actor actor, AgentSpec spec, Map<String, String> inputs);
}
