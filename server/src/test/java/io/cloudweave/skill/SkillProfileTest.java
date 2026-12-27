package io.cloudweave.skill;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.catalog.*;
import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class SkillProfileTest {
    private SkillProfile profile(List<String> tools) {
        return new SkillProfile(
                "工单",
                "先核对订单",
                "PRIVATE_STEPS",
                SkillProfile.Loading.ON_DEMAND,
                true,
                List.of("desk"),
                tools);
    }

    private AgentSpec spec(int budget) {
        return new AgentSpec(
                "工单",
                "",
                "查询",
                AgentSpec.Mode.AGENT,
                null,
                3,
                0,
                20,
                List.of("desk_ticket", "current_date"),
                "",
                List.of("workOrderId"),
                null,
                List.of("desk_ticket"),
                null,
                new RunLimits(null, budget),
                "ticket@1",
                null,
                null);
    }

    @Test
    void summaryDoesNotRevealStepsAndSearchReservesOneCall() {
        var skill = profile(List.of("desk_ticket"));
        assertThat(skill.prompt())
                .contains("先核对订单", "search_tools")
                .doesNotContain("PRIVATE_STEPS");
        skill.validate("desk", spec(3));
        assertThatThrownBy(() -> skill.validate("desk", spec(2))).isInstanceOf(Fault.class);
    }

    @Test
    void disallowScopeExpansionAndMissingRequiredTool() {
        assertThatThrownBy(() -> profile(List.of("desk_ticket")).validate("other", spec(4)))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(
                        () -> profile(List.of("desk_ticket", "unknown")).validate("desk", spec(4)))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> profile(List.of("current_date")).validate("desk", spec(4)))
                .isInstanceOf(Fault.class);
    }

    @Test
    void rejectAmbiguousOrEmptyProgressiveProfiles() {
        assertThatThrownBy(() -> profile(List.of("desk_ticket", "desk_ticket")).check())
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> profile(List.of()).check()).isInstanceOf(Fault.class);
    }
}
