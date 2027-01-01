package io.cloudweave.knowledge;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.Run;

public interface KnowledgePort {
    record Source(
            String sourceId,
            String title,
            String locator,
            String indexVersion,
            String excerpt,
            String kb,
            String documentKey) {
        public Run.Citation citation() {
            return new Run.Citation(sourceId, title, locator, indexVersion);
        }
    }

    Source source(Actor actor, UUID id);
}
