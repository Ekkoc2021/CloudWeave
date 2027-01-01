package io.cloudweave.knowledge;

import java.util.*;
import java.util.function.Consumer;
import io.cloudweave.identity.Actor;
import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.production.LaunchPolicy;

public interface RetrievalEnginePort {
    void validate(Actor actor, AgentSpec spec);
    List<KnowledgePort.Source> prepare(Actor actor, String base, String ref, String query, int topK,
            boolean fallback, Consumer<String> notify, UUID run, LaunchPolicy.Evidence limits);

    /** Only the trusted execution task sets the lane. Keep existing adapters source-compatible. */
    default List<KnowledgePort.Source> prepare(Actor actor, String base, String ref, String query, int topK,
            boolean fallback, Consumer<String> notify, UUID run, LaunchPolicy.Evidence limits, boolean assessment) {
        return prepare(actor, base, ref, query, topK, fallback, notify, run, limits);
    }
}
