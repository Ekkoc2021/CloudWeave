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
}
