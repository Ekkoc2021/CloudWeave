package io.cloudweave.knowledge;

import io.cloudweave.identity.Actor;
import java.util.UUID;

public interface CitationHistory {
    boolean cited(Actor actor, UUID id);
}
