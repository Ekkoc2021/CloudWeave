package io.cloudweave.tool;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.GuardPort;
import io.cloudweave.tool.ApprovalPolicy.Mode;
import io.cloudweave.tool.McpContracts.Target;

import org.junit.jupiter.api.Test;

import java.util.*;

class AccessPreviewTest {
    private final Actor member = new Actor(
            "line", "preview", "operator", false, Set.of("help"), Set.of(),
            MemberProfile.Role.VIEWER, MemberProfile.Channel.KEY, false, 1, null,
            new Rights(Set.of("help"), Set.of(), Set.of("ticket/WO-1", "ticket/zone:west")));
    private final Target target = new Target(
            new McpSettings.Binding("line", "ticket", "查看进度", "http://127.0.0.1/mcp", "id", null),
            "lookup", 256, false,
            JointAccess.pin(ContractSchema.parse("""
                    {"inputSchema":{"type":"object","additionalProperties":false,"required":["id","zones"],
                    "properties":{"id":{"type":"string"},"zones":{"type":"array","maxItems":3,
                    "items":{"type":"string"}}}}}
                    """), Map.of("zone", "/zones/*"), new Json(new ObjectMapper())),
            "desk");

    private ToolChecks inspect(boolean required, Mode mode, String zones) {
        var checks = new ToolChecks();
        ToolInspection.explain(member, target, required,
                Map.of("id", "WO-1", "zones", zones), mode, new GuardPort.ToolLimits(0, Set.of(), 3600, 30), checks);
        return checks;
    }

    @Test
    void changedGuardRevisionStopsToolPreview() {
        var guard = org.mockito.Mockito.mock(GuardPort.class);
        org.mockito.Mockito.when(guard.tools("line")).thenReturn(new GuardPort.ToolLimits(2, Set.of(), 3600, 30));
        var inspection = new ToolInspection(null, null, null, guard);
        assertThatThrownBy(() -> inspection.evaluate(member, "help", null, null, 1))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(409));
    }

    @Test
    void regionArrayUsesAllOrNothingAndNeverEchoesObjectValues() {
        assertThat(inspect(true, Mode.AUTO, "[\"west\"]").denied()).isFalse();
        var denied = inspect(true, Mode.AUTO, "[\"west\",\"east\"]");
        assertThat(denied.denied()).isTrue();
        assertThat(denied.snapshot()).extracting(PreviewChecks.Check::code)
                .contains("JOINT_DENIED");
        assertThat(denied.snapshot().toString())
                .contains("/zones/*").doesNotContain("WO-1", "west", "east");
    }

    @Test
    void optionalUnapprovedAccessIsHiddenUnlessAdmissionChecksIt() {
        var optional = inspect(false, Mode.AUTO, "[\"east\"]");
        assertThat(optional.denied()).isFalse();
        assertThat(optional.snapshot()).extracting(PreviewChecks.Check::status)
                .contains(PreviewChecks.Status.HIDDEN);
        assertThat(inspect(false, Mode.SINGLE, "[\"east\"]").denied()).isTrue();
        assertThat(inspect(false, Mode.DENY, "[\"west\"]").denied()).isTrue();
        assertThat(inspect(true, Mode.AUTO, "invalid").denied()).isTrue();
    }

    @Test
    void unavailableIdentityAndOpaqueFailuresDoNotShowRawInputs() {
        var checks = new PreviewChecks();
        checks.credential(PreviewMembers.CredentialState.IDP_REQUIRED);
        assertThat(checks.denied()).isFalse();
        checks.credential(PreviewMembers.CredentialState.NO_KEY);
        assertThat(checks.denied()).isTrue();
        checks.test("INPUT", "ticket", "校验未通过", () -> { throw Fault.invalid("private sample"); });
        assertThat(checks.snapshot().toString()).doesNotContain("private sample");
        assertThatThrownBy(() -> checks.test("INPUT", "ticket", "异常",
                () -> { throw new Fault(503, "UNAVAILABLE", "unavailable"); }))
                .isInstanceOf(Fault.class);
    }
}
