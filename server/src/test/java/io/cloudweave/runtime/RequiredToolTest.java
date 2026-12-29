package io.cloudweave.runtime;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class RequiredToolTest {
    @Test
    void thirdShortDecisionStopsBeforeDispatchAndThresholdIsStrict() {
        var e = new Execution(null, null, null, (k, v) -> fail());
        for (int i = 0; i < 4; i++) e.toolDecision(0);
        e.configure(
                new io.cloudweave.governance.Quota(
                        1, 10, 1, 200, 0, false, 10, 3, 0, 0, 0, 16, 80, 1000, Map.of()));
        e.toolDecision(15);
        e.toolDecision(15);
        e.toolDecision(16);
        e.toolDecision(1);
        e.toolDecision(1);
        assertThatThrownBy(() -> e.toolDecision(1))
                .isInstanceOfSatisfying(
                        Fault.class, f -> assertThat(f.code).isEqualTo("LOW_PROGRESS"));
    }

    @Test
    void blankOrUnrelatedResultsDoNotOpenTheGate() {
        var spec =
                new AgentSpec(
                        "demo",
                        "",
                        "test",
                        AgentSpec.Mode.COMPOSED,
                        "manual",
                        2,
                        3,
                        30,
                        List.of("lookup"),
                        "sample",
                        List.of("id"),
                        null,
                        List.of("lookup"),
                        null,
                        null,
                        null,
                        null,
                        null);
        var receipts = new ArrayList<Map<String, ?>>();
        var e =
                new Execution(
                        null,
                        null,
                        spec,
                        (kind, data) -> {
                            assertThat(kind).isEqualTo("tool.returned");
                            receipts.add(data);
                        });
        e.toolReturned("load_skill");
        assertThatThrownBy(e::requireTools).isInstanceOf(Fault.class);
        e.toolReturned("lookup");
        e.requireTools();
        assertThat(receipts)
                .containsExactly(
                        Map.of("step", 0, "name", "load_skill"),
                        Map.of("step", 0, "name", "lookup"));
    }
}
