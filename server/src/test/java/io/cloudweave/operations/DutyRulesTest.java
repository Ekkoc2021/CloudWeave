package io.cloudweave.operations;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.operations.DutyStore.Policy;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

class DutyRulesTest {
    private final Instant now = Instant.parse("2026-12-31T00:00:00Z");
    private final Policy policy = new Policy(1, true, "day", "night", 5, 2, 100, 30, 15, 60);

    private InboxStore.Task request(String state, int count, int age) {
        return new InboxStore.Task(
                "sample",
                "MCP:desk",
                UUID.randomUUID(),
                "operator",
                null,
                "desk",
                now.minusSeconds(120),
                now.plusSeconds(60),
                state,
                true,
                false,
                false,
                false,
                count,
                now.minusSeconds(age));
    }

    @Test
    void rejectInvalidOrUnsafeRoutes() {
        policy.validate();
        assertThrows(Fault.class, () -> policy.withRoster("day", "day").validate());
        assertThrows(
                Fault.class,
                () -> new Policy(0, true, "day", "night", 5, 1, 60, 60, 1, 1).validate());
        assertThrows(
                Fault.class, () -> new Policy(0, true, "day", null, 5, 1, 60, 30, 1, 1).validate());
        assertFalse(Policy.defaults().enabled());
    }

    @Test
    void exactBoundaryAndTerminalStates() {
        assertFalse(request("PENDING", 1, 4).canRemind(policy, now));
        assertTrue(request("PENDING", 1, 5).canRemind(policy, now));
        assertFalse(request("PENDING", 2, 360).canRemind(policy, now));
        assertFalse(request("PENDING", 0, 360).canRemind(Policy.defaults(), now));
        for (String state : new String[] {"REJECTED", "EXPIRED", "INVALIDATED", "APPROVED", "USED"})
            assertFalse(request(state, 0, 65).canRemind(policy, now));
    }

    @Test
    void noAutomaticApprovalOrSpareAfterDeparture() {
        var remaining = policy.withRoster(policy.backup(), null);
        assertTrue(remaining.enabled());
        assertNull(remaining.backup());
        assertFalse(remaining.withRoster(null, null).enabled());
    }
}
