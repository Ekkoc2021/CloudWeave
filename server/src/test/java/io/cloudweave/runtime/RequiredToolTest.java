package io.cloudweave.runtime;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class RequiredToolTest {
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
        var e = new Execution(null, null, spec, (k, v) -> fail("must not emit"));
        e.toolReturned("load_skill");
        assertThatThrownBy(e::requireTools).isInstanceOf(Fault.class);
        e.toolReturned("lookup");
        e.requireTools();
    }
}
