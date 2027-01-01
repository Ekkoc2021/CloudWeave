package io.cloudweave.workflow;

import java.util.UUID;

/**
 * Enterprise adapter contract. The endpoint is a stable non-secret destination identity.
 * Implementations must verify the receipt against the supplied original action and object. Do not
 * retry ambiguous writes. A STATUS request is strictly read only.
 */
public interface TicketPort extends TicketDestination {
    enum Method {
        APPLY,
        STATUS,
        UNDO
    }

    enum Outcome {
        APPLIED,
        COMPENSATED,
        REJECTED,
        UNDO_REJECTED,
        UNKNOWN
    }

    String endpoint(String project);

    Outcome request(String project, UUID id, String ticket, long version, Method method);

    default Outcome requestAt(String destination, String project, UUID id, String ticket,
            long version, Method method) {
        if (!endpoint(project).equals(destination)) return Outcome.UNKNOWN;
        return request(project, id, ticket, version, method);
    }
}
