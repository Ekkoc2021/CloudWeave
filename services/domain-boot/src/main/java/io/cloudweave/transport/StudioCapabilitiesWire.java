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

public final class StudioCapabilitiesWire {
    private StudioCapabilitiesWire() {}

    public record DraftRequest(Subject actor, String key) {}

    public record StageRequest(Subject actor, String key, long expected) {}

    public record AvailableVersionRequest(Subject actor, String key, UUID id) {}

    public record ReleaseVersionRequest(Subject actor, String key, UUID id) {}

    public record ValidateDelegateRequest(Subject actor, String parent, AgentSpec spec) {}

    public record LaunchRequest(String project) {}

    public record ChooseRequest(Subject actor, String key, UUID active) {}

    public record RulesRequest(String project) {}

    public record QuotaRequest(Subject actor, RegistryPort.Change<Quota> change) {}

    public record FlowRequest(Subject actor, String ref) {}

    public record ReviewObjectsRequest(Subject actor, FlowCatalogPort.Plan plan, Map<String,String> input, List<String> visited) {}
}
