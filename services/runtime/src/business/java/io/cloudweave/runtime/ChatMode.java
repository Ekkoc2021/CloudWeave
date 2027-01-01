package io.cloudweave.runtime;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.identity.Actor;
import io.cloudweave.model.*;

import org.springframework.stereotype.Component;

@Component
record ChatMode(ChatGateway models) implements ExecutionMode {
    public AgentSpec.Mode mode() {
        return AgentSpec.Mode.CHAT;
    }

    public void validate(Actor actor, AgentSpec spec) {}

    public boolean generate(Execution e) {
        e.answer = models.stream(e, e::delta);
        return false;
    }
}
