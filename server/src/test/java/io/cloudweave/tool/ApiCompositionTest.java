package io.cloudweave.tool;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import io.cloudweave.common.*;

import org.junit.jupiter.api.Test;

class ApiCompositionTest {
    final EnterpriseToolsTest env = new EnterpriseToolsTest();
    final String spec =
            """
            openapi: 3.1.0
            paths:
              /orders/{orderId}:
                get:
                  parameters:
                    - {in: path, name: orderId, schema: {type: string}}
                    - {in: query, name: note, schema: {$ref: '#/components/schemas/A'}}
            components:
              schemas:
                A: {$ref: '#/components/schemas/B'}
                B: {type: array, minItems: 1, items: {type: string}}
            """;

    @Test
    void followsChainAndEncodesRepeatedKeys() {
        var schema = new OpenApiTools(spec, env.json).schema(env.get);
        env.transport.verify(env.get, schema, "");
        var data =
                ContractSchema.parse(
                        """
                        {"orderId":"id","note":["A & B","C/D"]}
                        """);
        assertThat(HttpTools.address(env.get, data).toString())
                .endsWith("/orders/id?note=A%20%26%20B&note=C%2FD");
    }

    @Test
    void rejectsRecursiveChainsAndUnsupportedEncoding() {
        for (String invalid :
                new String[] {
                    spec.replace("schemas/B", "schemas/A"),
                    spec.replace("name: note", "name: note, explode: false")
                })
            assertThatThrownBy(() -> new OpenApiTools(invalid, env.json).schema(env.get))
                    .isInstanceOf(Fault.class);
    }

    @Test
    void combinesOnlyCompatibleObjects() {
        var source =
                spec.replace(
                        "{type: array, minItems: 1, items: {type: string}}",
                        "{allOf: [{properties: {a: {type: string}}, required: [a]}, {properties:"
                                + " {b: {type: boolean}}, required: [b]}]}");
        JsonNode node = new OpenApiTools(source, env.json).schema(env.get).at("/properties/note");
        ContractSchema.check(node);
        assertThat(node.path("required").size()).isEqualTo(2);
        for (String invalid :
                new String[] {
                    source.replace("b: {type: boolean}", "a: {type: boolean}"),
                    source.replace("required: [a]", "additionalProperties: false")
                })
            assertThatThrownBy(() -> new OpenApiTools(invalid, env.json).schema(env.get))
                    .isInstanceOf(Fault.class);
    }
}
