package io.cloudweave.workflow;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.workflow.FlowDefinition.*;
import io.cloudweave.workflow.TicketGateway.*;
import io.cloudweave.workflow.TicketOutbox.*;
import io.cloudweave.workflow.TicketPort.*;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.*;

class TicketSafetyTest {
    private Node approval(String target, Review review, String next) {
        return new Node(
                "confirm",
                Kind.APPROVAL,
                "审批",
                "input",
                next,
                List.of(),
                null,
                null,
                null,
                null,
                review,
                null,
                0,
                0,
                new Effect(Operation.DISPATCH_TICKET, target, 1L));
    }

    @Test
    void onlyLiteralTargetsAndFinalIndependentReview() {
        approval("WO-5", Review.OWNER, "END").check();
        assertThrows(Fault.class, () -> approval("WO-5", Review.ADMIN, "END").check());
        assertThrows(Fault.class, () -> approval("WO-5", Review.OWNER, "next").check());
        assertThrows(Fault.class, () -> approval("WO-{input}", Review.OWNER, "END").check());
    }

    private Attempt task(State s, int checks) {
        return new Attempt(UUID.randomUUID(), "line", "WO-5", 1, "test", s, checks, 1);
    }

    @Test
    void ambiguousReceiptNeverSchedulesAnotherWrite() {
        for (var state : List.of(State.SENDING, State.VERIFY, State.UNDOING, State.VERIFY_UNDO)) {
            var a = task(state, 0);
            assertEquals(
                    a.undo() ? State.VERIFY_UNDO : State.VERIFY,
                    TicketOutbox.resolve(a, Outcome.UNKNOWN));
        }
        assertEquals(State.MANUAL, TicketOutbox.resolve(task(State.VERIFY, 3), Outcome.UNKNOWN));
        assertEquals(
                State.MANUAL, TicketOutbox.resolve(task(State.VERIFY_UNDO, 3), Outcome.APPLIED));
        assertEquals(
                State.COMPENSATED,
                TicketOutbox.resolve(task(State.VERIFY_UNDO, 3), Outcome.COMPENSATED));
        assertEquals(State.BLOCKED, TicketOutbox.resolve(task(State.SENDING, 0), Outcome.REJECTED));
    }

    @Test
    void noImplicitDestinationOrPlaintextRemote() {
        var empty = new TicketGateway(new Settings(null), null);
        assertThrows(Fault.class, () -> empty.endpoint("line"));
        for (String url :
                List.of(
                        "http://example.org/tickets",
                        "https://user@example.org/tickets",
                        "https://example.org/tickets?a=1",
                        "https://example.org/other")) {
            var binding = new Binding("line", URI.create(url), "a".repeat(40));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new TicketGateway(new Settings(List.of(binding)), null));
            assertEquals("line", binding.toString());
        }
    }
}
