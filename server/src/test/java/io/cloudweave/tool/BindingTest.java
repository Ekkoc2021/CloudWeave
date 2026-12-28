package io.cloudweave.tool;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;

import java.util.*;

class BindingTest {
    @Test
    void publishRequiresBothToolAndParameter() {
        var b =
                new McpSettings.Binding(
                        "line", "lookup", "查工单", "https://mcp.example.com/mcp", "orderId", null);
        var tools =
                new ToolCatalog(
                        new McpSettings(List.of(b), List.of()),
                        null,
                        null,
                        org.mockito.Mockito.mock(McpDirectory.class),
                        null,
                        null,
                        null,
                        null);
        var actor = new Actor("line", "web", "admin", true, Set.of(), Set.of());
        assertThatThrownBy(() -> tools.validate(actor, app("lookup", List.of())))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> tools.validate(actor, app("other", List.of("orderId"))))
                .isInstanceOf(Fault.class);
        tools.validate(actor, app("lookup", List.of("orderId")));
    }

    private AgentSpec app(String name, List<String> params) {
        return new AgentSpec(
                "demo",
                "",
                "demo",
                AgentSpec.Mode.AGENT,
                null,
                1,
                0,
                20,
                List.of(name),
                "",
                params);
    }
}
