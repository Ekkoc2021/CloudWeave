package io.cloudweave.knowledge;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface RetrievalPlansPort {
    RetrievalProfile resolve(Actor actor, String ref, String base, int topK);
    void verify(Actor a, io.cloudweave.catalog.AgentSpec spec);
}
