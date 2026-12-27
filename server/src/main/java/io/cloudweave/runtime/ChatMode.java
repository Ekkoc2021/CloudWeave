package io.cloudweave.runtime;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.identity.Actor;
import io.cloudweave.model.*;

import org.springframework.stereotype.Component;

@Component
record ChatMode(ModelDirectory models) implements ExecutionMode {
    public AgentSpec.Mode mode() {
        return AgentSpec.Mode.CHAT;
    }

    public void validate(Actor actor, AgentSpec spec) {}

    public boolean generate(Execution e) {
        e.answer =
                models.target(e.actor, null, ModelProfile.Kind.CHAT).client().stream(
                        e.messages, e::delta);
        return false;
    }
}
