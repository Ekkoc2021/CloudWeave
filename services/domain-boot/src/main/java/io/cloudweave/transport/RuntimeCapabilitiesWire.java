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

public final class RuntimeCapabilitiesWire {
    private RuntimeCapabilitiesWire() {}

    public record TrialStatsRequest(UUID trial, UUID release) {}

    public record MemoryRequest(Subject actor, AgentSpec spec) {}

    public record ValidateReleaseRequest(Subject actor, AgentSpec spec) {}

    public record ValidateFlowRequest(FlowDefinition definition) {}

    public record ScheduledRequest(String project, String target, long version) {}

    public record CitedRequest(Subject actor, UUID id) {}

    public record GuardRequest(String project) {}

    public record CheckTextRequest(Subject actor, String text, Map<String,String> fields) {}

    public record PreviewTextRequest(Subject owner, long revision, String text, Map<String,String> fields) {}

    public record CompactRequest(String text) {}
}
