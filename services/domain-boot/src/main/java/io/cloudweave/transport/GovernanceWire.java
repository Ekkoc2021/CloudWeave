package io.cloudweave.transport;

import io.cloudweave.governance.BillingPort;
import io.cloudweave.governance.Quota;
import java.util.Map;
import java.util.UUID;

public final class GovernanceWire {
    private GovernanceWire() {}

    public record Access(Subject actor, UUID id) {}
    public record Policy(String project, Quota quota) {}
    public record Receipt(BillingPort.Reservation reservation, Map<String, Long> timing) {}
}
