package io.cloudweave.knowledge;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.RegistryPort;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class RetrievalPlans implements RetrievalPlansPort {
    private final RegistryPort registry;
    private final RetrievalProfile legacy;

    public RetrievalPlans(
            RegistryPort registry, @Value("${cw.semantic-threshold:0.48}") double threshold) {
        this.registry = registry;
        legacy = RetrievalProfile.legacy(threshold);
    }

    public RetrievalProfile resolve(Actor actor, String ref, String base, int topK) {
        var p =
                ref == null
                        ? legacy
                        : registry.resolve(
                                actor, RegistryPort.Kind.RETRIEVAL, ref, RetrievalProfile.class);
        for (var key : p.bases(base, topK)) if (!actor.canRead(key)) throw Fault.missing();
        return p;
    }

    public void verify(Actor a, AgentSpec spec) {
        if (spec.retrievalRef() != null)
            resolve(a, spec.retrievalRef(), spec.knowledgeBase(), spec.topK());
    }
}
