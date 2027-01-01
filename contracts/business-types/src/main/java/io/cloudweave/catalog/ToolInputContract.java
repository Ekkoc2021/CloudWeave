package io.cloudweave.catalog;

import io.cloudweave.identity.Actor;

import java.util.Map;

/** Published input contract, derived from the project's registered tool bindings. */
public interface ToolInputContract {
    java.util.List<String> allowed(Actor actor);

    Map<String, String> parameters(Actor actor);

    record Offer(String name, String description, String parameter,
            com.fasterxml.jackson.databind.JsonNode schema, com.fasterxml.jackson.databind.JsonNode arguments) {
        public Offer {
            // Jackson maps a JSON null to NullNode for tree fields. Fixed MCP tools have no
            // registered schema and must retain the same single-parameter callback after RPC.
            if (schema != null && schema.isNull()) schema = null;
        }
    }

    java.util.List<Offer> offers(Actor actor, AgentSpec spec, Map<String, String> inputs,
            java.util.List<String> visible);

    void validateDefinition(Actor actor, AgentSpec spec);

    void verify(Actor actor, String key, AgentSpec spec);

    void validateInputs(Actor actor, AgentSpec spec, Map<String, String> inputs);
}
