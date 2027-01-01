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
                        org.mockito.Mockito.mock(McpDirectory.class),
                        null,
                        null);
        var actor = new Actor("line", "web", "admin", true, Set.of(), Set.of());
        assertThatThrownBy(() -> tools.validate(actor, app("lookup", List.of())))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> tools.validate(actor, app("other", List.of("orderId"))))
                .isInstanceOf(Fault.class);
        tools.validate(actor, app("lookup", List.of("orderId")));
    }

    @Test
    void runtimeOfferExposesOnlyAllowedObjectsAndNoDestinationOrCredential() {
        var json = new io.cloudweave.common.Json(new com.fasterxml.jackson.databind.ObjectMapper());
        var binding = new McpSettings.Binding("line", "lookup", "ticket status",
                "https://mcp.example.com/mcp", "orderId", "secret-placeholder");
        var catalog = new ToolCatalog(new McpSettings(List.of(binding), List.of()), json,
                org.mockito.Mockito.mock(McpDirectory.class), null, null);
        var spec = app("lookup", List.of("orderId"));
        var member = new Actor("line", "client", "user", false, Set.of(), Set.of());
        var admin = new Actor("line", "client", "admin", true, Set.of(), Set.of());
        var input = Map.of("orderId", "WO-21");
        assertThat(catalog.offers(member, spec, input, List.of("lookup"))).isEmpty();
        var choices = catalog.offers(admin, spec, input, List.of("lookup"));
        assertThat(choices).hasSize(1);
        assertThat(json.write(choices)).contains("WO-21", "lookup")
                .doesNotContain("mcp.example.com", "secret-placeholder");
        assertThatThrownBy(() -> catalog.offers(admin, spec, input, List.of("another")))
                .isInstanceOf(Fault.class);
    }

    @Test
    void fixedAndRegisteredOffersKeepTheirDistinctCallbacksAcrossJson() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var arguments = mapper.createObjectNode().put("workOrderId", "WO-21");
        var fixed = new io.cloudweave.catalog.ToolInputContract.Offer(
                "lookup_ticket", "status", "workOrderId", null, arguments);
        var registered = new io.cloudweave.catalog.ToolInputContract.Offer(
                "custom", "registered", "workOrderId", mapper.createObjectNode().put("type", "object"), arguments);
        var offers = mapper.readValue(mapper.writeValueAsBytes(List.of(fixed, registered)),
                io.cloudweave.catalog.ToolInputContract.Offer[].class);
        assertThat(offers).containsExactly(fixed, registered);
        assertThat(offers[0].schema()).isNull();
        assertThat(offers[1].schema().path("type").asText()).isEqualTo("object");
    }

    @Test
    void toolProjectLockIsIndependentOfTheStudioDraftTransaction() {
        var db = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var store = new InvocationStore(db, null, null, null, null);
        store.lockProject("line");
        org.mockito.Mockito.verify(db).query(org.mockito.ArgumentMatchers.contains("pg_advisory_xact_lock"),
                org.mockito.ArgumentMatchers.any(org.springframework.jdbc.core.RowCallbackHandler.class),
                org.mockito.ArgumentMatchers.eq("cw.tool.approval.line"));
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
