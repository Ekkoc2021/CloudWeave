package io.cloudweave.runtime;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.identity.Actor;
import io.cloudweave.knowledge.RagMode;
import io.cloudweave.tool.AgentMode;

import org.springframework.stereotype.Component;

/** Reuse the same authorization, evidence and tool gates as the standalone modes. */
@Component
record ComposedMode(ChatMode chat, RagMode rag, AgentMode agent) implements ExecutionMode {
    public AgentSpec.Mode mode() {
        return AgentSpec.Mode.COMPOSED;
    }

    public void validate(Actor actor, AgentSpec spec) {
        /* individual capabilities own the checks */
    }

    @Override
    public void prepare(Execution e) {
        if (e.spec.usesTools()) agent.prepare(e);
        if (e.spec.grounded()) rag.prepare(e);
    }

    public boolean generate(Execution e) {
        if (e.spec.usesTools()) return agent.generate(e);
        if (e.spec.grounded()) return rag.generate(e);
        return chat.generate(e);
    }

    @Override
    public void verify(Execution e) {
        if (e.spec.grounded()) rag.verify(e);
    }
}
