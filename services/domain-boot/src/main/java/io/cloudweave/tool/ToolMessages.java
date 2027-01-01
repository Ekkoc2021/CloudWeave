package io.cloudweave.tool;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.catalog.ToolInputContract;
import io.cloudweave.production.GuardPolicy;
import io.cloudweave.runtime.Run;
import io.cloudweave.transport.Subject;
import io.cloudweave.workflow.TicketPort;
import java.util.*;

/** Private request payloads. No target URI, API credential, SQL or executable callback. */
final class ToolMessages {
    private ToolMessages() {}
    record Configuration(Subject owner, String key, ApprovalPolicy.Change change) {}
    record Admission(Subject caller, String key, CatalogPort.Published release,
            Run.Input input, String idem) {}
    record Binding(Admission admission, UUID run) {}
    record Rollback(Subject caller, UUID run) {}
    record Examples(Subject caller, String key, AgentSpec spec, List<Map<String, String>> samples) {}
    record Inspection(Subject caller, String key, AgentSpec spec, Run.Input input, GuardPolicy policy, boolean child) {}
    record Definition(Subject caller, String key, AgentSpec spec) {}
    record Validation(Subject caller, AgentSpec spec, Map<String, String> inputs, boolean checkInputs) {}
    record OfferRequest(Subject caller, AgentSpec spec, Map<String, String> inputs, List<String> visible) {}
    record Choices(List<ToolInputContract.Offer> values) {}
    record Ticket(String project, UUID id, String ticket, long version, TicketPort.Method method, String destination) {}
}
