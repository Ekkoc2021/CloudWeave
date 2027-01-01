package io.cloudweave.transport;

import io.cloudweave.catalog.*;
import io.cloudweave.context.*;
import io.cloudweave.governance.*;
import io.cloudweave.knowledge.*;
import io.cloudweave.production.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.skill.Compaction;
import io.cloudweave.workflow.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.transport.*;
import java.util.*;

public final class KnowledgeCapabilitiesWire {
    private KnowledgeCapabilitiesWire() {}

    public record RetrievalRequest(Subject actor, String ref, String base, int topK) {}

    public record VerifyRetrievalRequest(Subject actor, AgentSpec spec) {}

    public record ValidateSearchRequest(Subject actor, AgentSpec spec) {}
}
