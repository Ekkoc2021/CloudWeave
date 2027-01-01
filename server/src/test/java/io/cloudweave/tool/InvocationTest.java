package io.cloudweave.tool;

import io.cloudweave.tool.ApprovalPolicy.*;

import static io.cloudweave.tool.Invocation.*;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.Run;

import org.junit.jupiter.api.Test;

import java.util.*;

class InvocationTest {
    private final Json json = new Json(new ObjectMapper().findAndRegisterModules());

    @Test
    void inputBindingIsStableAcrossKeyOrderingAndPinsConversationAndTicket() {
        var first = new LinkedHashMap<String, String>();
        first.put("order", "WO-21");
        first.put("region", "A");
        var second = new LinkedHashMap<String, String>();
        second.put("region", "A");
        second.put("order", "WO-21");
        var id = UUID.randomUUID();
        var input = new Run.Input("synthetic", null, first);
        var digest = fingerprint(json, id, input);
        assertThat(digest)
                .hasSize(64)
                .doesNotContain("WO-21")
                .isEqualTo(fingerprint(json, id, new Run.Input("synthetic", null, second)))
                .isNotEqualTo(fingerprint(json, UUID.randomUUID(), input))
                .isNotEqualTo(
                        fingerprint(
                                json, id, new Run.Input("synthetic", UUID.randomUUID(), first)));
        second.put("region", "B");
        assertThat(fingerprint(json, id, new Run.Input("synthetic", null, second)))
                .isNotEqualTo(digest);
    }

    @Test
    void targetBindingPinsAddressAndEveryArgumentWithoutLeakingCredentials() {
        var binding =
                new McpSettings.Binding(
                        "p",
                        "lookup",
                        "ticket",
                        "https://tools.example.test/a",
                        "ticket",
                        "fixture-secret");
        var changed =
                new McpSettings.Binding(
                        "p",
                        "lookup",
                        "ticket",
                        "https://tools.example.test/b",
                        "ticket",
                        "fixture-secret");
        var args = json.mapper().createObjectNode().put("ticket", "WO-21").put("region", "A");
        var original = Claim.of(json, McpContracts.Target.fixed(binding), args);
        assertThat(original).isNotEqualTo(Claim.of(json, McpContracts.Target.fixed(changed), args));
        assertThat(original)
                .isNotEqualTo(
                        Claim.of(
                                json,
                                McpContracts.Target.fixed(binding),
                                args.deepCopy().put("region", "B")));
        assertThat(json.write(original)).doesNotContain("https://", "region", "fixture-secret");
    }

    @Test
    void samePersonWithAnotherClientCannotReviewAndAnAdminNeedsTheExactObject() {
        var row =
                new Ticket(
                        UUID.randomUUID(),
                        "p",
                        "app",
                        1,
                        UUID.randomUUID(),
                        "test",
                        "maker",
                        null,
                        "hash",
                        1,
                        List.of(new Claim("lookup", "WO-21", "signature", false)),
                        1,
                        State.PENDING,
                        null,
                        null,
                        List.of());
        var self = new Actor("p", "different", "maker", true, Set.of(), Set.of());
        assertThatThrownBy(() -> row.requireReviewer(self)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> row.requireReviewer(admin("lookup/WO-22")))
                .isInstanceOf(Fault.class);
        row.requireReviewer(admin("lookup/WO-21"));
    }

    private Actor admin(String right) {
        return new Actor(
                "p",
                "review",
                "checker",
                true,
                Set.of(),
                Set.of(),
                MemberProfile.Role.ADMIN,
                MemberProfile.Channel.KEY,
                false,
                1,
                null,
                new Rights(Set.of(), Set.of(), Set.of(right)));
    }
}
