package io.cloudweave.workflow;

import java.util.Optional;

/**
 * The read-only integration cannot apply, undo, verify an outbox action or modify workflow state.
 */
public interface TicketInquiryPort {
    enum State {
        OPEN,
        DISPATCHED,
        ACCEPTED,
        CLOSED,
        CANCELLED
    }

    record Snapshot(String ticket, long version, State state) {}

    static io.cloudweave.common.Fault unavailable() {
        return new io.cloudweave.common.Fault(502, "INQUIRY_FAILED", "工单状态未确认，请稍后重新查证");
    }

    Optional<Snapshot> find(String project, String allowedTicket);
}
