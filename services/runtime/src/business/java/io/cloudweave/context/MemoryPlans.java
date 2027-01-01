package io.cloudweave.context;

import io.cloudweave.catalog.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.RegistryPort;

import org.springframework.stereotype.Service;

@Service
public record MemoryPlans(
        RegistryPort registry, VikingClient viking, io.cloudweave.model.ModelDirectoryPort models)
        implements MemoryPlansPort, ReleaseCheck {
    public MemoryProfile resolve(Actor actor, AgentSpec spec) {
        if (spec.memoryRef() == null) return null;
        var p =
                registry.resolve(
                        actor, RegistryPort.Kind.MEMORY, spec.memoryRef(), MemoryProfile.class);
        p.bind(spec.historyTurns());
        return p;
    }

    @Override
    public void validate(Actor actor, AgentSpec spec) {
        var p = resolve(actor, spec);
        if (p != null && p.archive() != null && p.archive().embeddingRef() != null)
            models.target(
                    actor,
                    p.archive().embeddingRef(),
                    io.cloudweave.model.ModelProfile.Kind.EMBEDDING);
        if (p != null && p.mode() == MemoryProfile.Mode.SHADOW) viking.check(actor.project());
    }
}
