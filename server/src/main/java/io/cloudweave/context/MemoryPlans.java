package io.cloudweave.context;

import io.cloudweave.catalog.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.Registry;

import org.springframework.stereotype.Service;

@Service
public record MemoryPlans(Registry registry, VikingClient viking) implements ReleaseCheck {
    public MemoryProfile resolve(Actor actor, AgentSpec spec) {
        if (spec.memoryRef() == null) return null;
        var p =
                registry.resolve(
                        actor, Registry.Kind.MEMORY, spec.memoryRef(), MemoryProfile.class);
        p.bind(spec.historyTurns());
        return p;
    }

    @Override
    public void validate(Actor actor, AgentSpec spec) {
        var p = resolve(actor, spec);
        if (p != null && p.mode() == MemoryProfile.Mode.SHADOW) viking.check(actor.project());
    }
}
