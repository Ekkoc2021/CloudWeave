package io.cloudweave.context;

import io.cloudweave.identity.Actor;

import java.util.List;
import java.util.UUID;

/** Future remote providers (e.g. OpenViking) must maintain all six scope dimensions. */
public interface ContextProvider {
    record Scope(Actor actor, String agentKey, UUID conversationId, UUID releaseId) {}

    record Turn(String question, String answer) {}

    List<Turn> recall(Scope scope, int turns, int maxChars);
}
