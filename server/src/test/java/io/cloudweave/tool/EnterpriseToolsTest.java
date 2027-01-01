package io.cloudweave.tool;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import io.cloudweave.common.*;
import io.cloudweave.tool.EnterpriseSettings.Operation;

import org.junit.jupiter.api.Test;

import java.util.*;

class EnterpriseToolsTest {
    final Json json = new Json(new ObjectMapper());

    private Operation route(String method, String path, boolean approved) {
        return new Operation(
                "alpha",
                "orders",
                "detail",
                method,
                "https://service.example",
                path,
                "orderId",
                Set.of("orderId", "note"),
                approved,
                "not-a-credential",
                2000,
                null);
    }

    final Operation get = route("GET", "/orders/{orderId}", true);
    final String yaml =
            """
            openapi: 3.0.3
            paths:
              /orders/{orderId}:
                get:
                  parameters:
                    - in: path
                      name: orderId
                      required: true
                      schema:
                        type: string
                    - in: query
                      name: note
                      schema:
                        type: string
            """;
    final HttpTools transport =
            new HttpTools(new EnterpriseSettings(List.of(get), null, null), json);

    @Test
    void deploymentControlsRoutes() {
        for (String path : List.of("//other", "/a/../b", "/a?x", "/{unknown}", "/%2f", "/a#part"))
            assertThatThrownBy(() -> route("GET", path, true)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> route("GET", "/x", false)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> route("DELETE", "/x", true)).isInstanceOf(Fault.class);
        assertThat(get.toString()).doesNotContain("not-a-credential");
    }

    @Test
    void yamlConversionIsLocalAndObjectGrantRequired() {
        var s = new OpenApiTools(yaml, json).schema(get);
        var verified = transport.verify(get, s, "/data");
        assertThat(transport.current(get, verified.contract())).isTrue();
        assertThat(transport.current(route("GET", "/v2", true), verified.contract())).isFalse();
        assertThatThrownBy(() -> transport.verify(get, s, "data")).isInstanceOf(Fault.class);
        var open = (com.fasterxml.jackson.databind.node.ObjectNode) s.deepCopy();
        open.remove("required");
        assertThatThrownBy(() -> transport.verify(get, open, "")).isInstanceOf(Fault.class);
    }

    @Test
    void encodedQueryCannotChangeTheRoute() {
        var params =
                json.mapper().createObjectNode().put("orderId", "WO-21").put("note", "a & b=x");
        assertThat(HttpTools.address(get, params).toString())
                .isEqualTo("https://service.example/orders/WO-21?note=a%20%26%20b%3Dx");
        for (String value : List.of("..", ".", "x/y", "x?q", "%20"))
            assertThatThrownBy(() -> HttpTools.address(get, params.put("orderId", value)))
                    .isInstanceOf(Fault.class);
    }

    @Test
    void rejectAmbiguousImports() {
        for (String bad :
                List.of(
                        yaml.replace("in: query", "in: header"),
                        yaml.replace("type: string", "$ref: https://ignored.invalid/schema"),
                        yaml.replace("name: note", "name: orderId"),
                        yaml.replace("type: string", "type: string\n            type: number")))
            assertThatThrownBy(() -> new OpenApiTools(bad, json).schema(get))
                    .isInstanceOf(Fault.class);
    }

    @Test
    void callbackPinsEveryField() {
        var shape = new OpenApiTools(yaml, json).schema(get);
        var schema = transport.verify(get, shape, "").contract();
        var binding =
                new McpSettings.Binding(
                        "alpha", "orders_detail", "query", get.address(), "orderId", null);
        var target = new McpContracts.Target(binding, "detail", 120, false, schema, "orders");
        String expected = "{\"orderId\":\"A01\",\"note\":\"ok\"}";
        var cb =
                new ToolCallbacks(json).bound(new io.cloudweave.catalog.ToolInputContract.Offer(
                        binding.name(), binding.description(), binding.parameter(), target.schema(),
                        ContractSchema.parse(expected)), ContractSchema.parse(expected), data -> "ok");
        assertThat(cb.call(expected)).isEqualTo("ok");
        assertThatThrownBy(() -> cb.call(expected.replace("ok", "bad")))
                .isInstanceOfSatisfying(Fault.class, e -> assertThat(e.status).isEqualTo(403));
        assertThatThrownBy(() -> cb.call(expected.replace("note", "newField")))
                .isInstanceOf(Fault.class);
    }
}
