package io.cloudweave.catalog;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class CombinationTest {
    private AgentSpec spec(String kb, List<String> tools, List<String> required) {
        return new AgentSpec(
                "组合",
                "",
                "demo",
                AgentSpec.Mode.COMPOSED,
                kb,
                3,
                2,
                60,
                tools,
                "skill",
                List.of("id"),
                "chat@1",
                required,
                null,
                null,
                null,
                null,
                null);
    }

    @Test
    void legacySpecUsesTheOriginalCeilings() {
        var limits = spec(null, List.of(), List.of()).limits();
        assertThat(limits.historyChars()).isEqualTo(12000);
        assertThat(limits.toolCalls()).isEqualTo(4);
    }

    @Test
    void rejectsRequiredToolsExceedingBudget() {
        var required = List.of("lookup", "status");
        var s =
                new AgentSpec(
                        "助手",
                        "",
                        "test",
                        AgentSpec.Mode.AGENT,
                        null,
                        3,
                        0,
                        30,
                        required,
                        "",
                        List.of(),
                        null,
                        required,
                        null,
                        new RunLimits(null, 1),
                        null,
                        null,
                        null);
        assertThatThrownBy(s::check).isInstanceOf(Fault.class).hasMessageContaining("上限");
    }

    @Test
    void capabilitiesAreIndependent() {
        for (String kb : Arrays.asList(null, "manual")) {
            for (var tools : List.of(List.<String>of(), List.of("lookup"))) {
                var s = spec(kb, tools, tools);
                s.check();
                assertThat(s.grounded()).isEqualTo(kb != null);
                assertThat(s.usesHistory()).isTrue();
                assertThat(s.usesTools()).isEqualTo(!tools.isEmpty());
            }
        }
    }

    @Test
    void mandatoryToolCannotEscapeAllowlist() {
        assertThatThrownBy(() -> spec("manual", List.of("lookup"), List.of("write")).check())
                .isInstanceOf(Fault.class);
    }
}
