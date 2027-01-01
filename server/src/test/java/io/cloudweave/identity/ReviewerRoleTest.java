package io.cloudweave.identity;

import io.cloudweave.tool.ToolReviewer;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.MemberProfile.Channel;
import io.cloudweave.identity.MemberProfile.Role;

import org.junit.jupiter.api.Test;

import java.util.Set;

class ReviewerRoleTest {
    private static final Rights RANGE =
            new Rights(Set.of("desk"), Set.of(), Set.of("lookup_ticket/WO-21"));

    private Actor subject(Channel channel) {
        return new Actor(
                "line-a",
                "client",
                "reviewer",
                false,
                RANGE.agents(),
                Set.of("kb"),
                Role.REVIEWER,
                channel,
                false,
                1,
                null,
                RANGE);
    }

    @Test
    void reviewDoesNotImplyRunReadOrManage() {
        var actor = subject(Channel.CONSOLE);
        ToolReviewer.require(actor);
        assertTrue(ToolReviewer.canReview(actor, "desk", "lookup_ticket", "WO-21"));
        assertFalse(ToolReviewer.canReview(actor, "other", "lookup_ticket", "WO-21"));
        assertFalse(ToolReviewer.canReview(actor, "desk", "lookup_ticket", "WO-22"));
        assertFalse(ToolReviewer.canReview(actor, "desk", "other", "WO-21"));
        assertFalse(actor.canCall("lookup_ticket", "WO-21"));
        assertFalse(actor.canUse("desk"));
        assertFalse(actor.canRead("kb"));
        assertThrows(Fault.class, actor::manage);
    }

    @Test
    void cannotIssueAsServiceKey() {
        var actor = subject(Channel.KEY);
        assertThrows(Fault.class, () -> ToolReviewer.require(actor));
        assertFalse(ToolReviewer.canReview(actor, "desk", "lookup_ticket", "WO-21"));
        assertFalse(new ReviewerLinkApi.Proof("line-a", 1, "secret").toString().contains("secret"));
    }
}
