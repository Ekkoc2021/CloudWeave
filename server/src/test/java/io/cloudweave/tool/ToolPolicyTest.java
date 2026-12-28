package io.cloudweave.tool;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;

import java.util.*;

class ToolPolicyTest {
    @Test
    void serviceBindingIsScoped() {
        var b =
                new McpSettings.Binding(
                        "line-a",
                        "lookup",
                        "查询指定工单",
                        "https://mcp.example.com/mcp",
                        "orderId",
                        null);
        var catalog =
                new ToolCatalog(
                        new McpSettings(List.of(b), List.of()),
                        null,
                        null,
                        org.mockito.Mockito.mock(McpDirectory.class),
                        null,
                        null,
                        null,
                        null);
        assertThat(catalog.allowed(new Actor("line-a", "demo", "admin", true, Set.of(), Set.of())))
                .contains("lookup");
        assertThat(catalog.allowed(new Actor("line-b", "demo", "admin", true, Set.of(), Set.of())))
                .doesNotContain("lookup");
    }

    @Test
    void rejectsCredentialsAndPlainHttp() {
        assertThatThrownBy(() -> ReadOnlyMcp.endpoint("http://mcp.example.com"))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> ReadOnlyMcp.endpoint("https://mcp.example.com/?token=value"))
                .isInstanceOf(Fault.class);
    }
}
