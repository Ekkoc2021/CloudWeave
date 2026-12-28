package io.cloudweave.catalog;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class StudioSpecTest {
    private static final String CONTRACT =
            """
{"type":"object","additionalProperties":false,"properties":{
"id":{"type":"string","minLength":2,"maxLength":8},
"ok":{"type":"boolean"},
"parts":{"type":"array","items":{"type":"object","additionalProperties":false,"properties":{
"n":{"type":"integer","minimum":1,"maximum":5}},"required":["n"]},"maxItems":2}},
"required":["id","parts"]}
""";
    private final com.fasterxml.jackson.databind.JsonNode schema = ContractSchema.parse(CONTRACT);

    private AgentSpec agent(StudioSpec studio) {
        return new AgentSpec(
                "a",
                "",
                "rules",
                AgentSpec.Mode.CHAT,
                null,
                3,
                0,
                12,
                List.of(),
                "",
                List.of("id", "parts", "ok"),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                studio);
    }

    @Test
    void typedStringTransportAndClosedNestedShape() {
        ContractSchema.check(schema);
        var args =
                ContractSchema.arguments(
                        schema, Map.of("id", "WO-22", "ok", "true", "parts", "[{\"n\":2}]"), false);
        assertThat(args.get("ok").booleanValue()).isTrue();
        for (String body :
                List.of(
                        "[{\"n\":1,\"bad\":2}]",
                        "[{\"n\":0}]",
                        "[{}]",
                        "false",
                        "[{\"n\":\"1\"}]",
                        "[{\"n\":1,\"n\":2}]",
                        "[] []"))
            assertThatThrownBy(
                            () ->
                                    ContractSchema.arguments(
                                            schema, Map.of("id", "WO", "parts", body), false))
                    .isInstanceOf(Fault.class);
    }

    @Test
    void unknownOrOpenKeywordsFailClosed() {
        for (String bad :
                List.of(
                        CONTRACT.replace("false", "true"),
                        CONTRACT.replace("minLength", "pattern"),
                        CONTRACT.replace("integer", "time"),
                        CONTRACT.replace("maxItems\":2", "maxItems\":300")))
            assertThatThrownBy(() -> ContractSchema.check(ContractSchema.parse(bad)))
                    .isInstanceOf(Fault.class);
    }

    @Test
    void substitutionIsLiteralAndSinglePass() {
        var s = new StudioSpec(schema, null, "{{message}} / {{input.id}}", null, null, null);
        agent(s).check();
        assertThat(s.render("{{input.id}}", Map.of("id", "$1\\x")))
                .isEqualTo("{{input.id}} / $1\\x");
        assertThatThrownBy(() -> s.render("hello", Map.of())).isInstanceOf(Fault.class);
        for (var bad :
                List.of(
                        "{{message}} {{input.other}}",
                        "{{message}}{{message}}",
                        "{{system}}",
                        "{{message}} {{ T(foo) }}"))
            assertThatThrownBy(
                            () -> agent(new StudioSpec(null, null, bad, null, null, null)).check())
                    .isInstanceOf(Fault.class);
    }

    @Test
    void outputRejectsTextMarkdownAndPartialObjects() {
        var s = new StudioSpec(null, schema, null, null, null, null);
        s.verify("{\"id\":\"WO\",\"parts\":[]}");
        for (String bad : List.of("not-json", "{}", "{\"id\":\"WO\",\"parts\":[]} tail"))
            assertThatThrownBy(() -> s.verify(bad))
                    .isInstanceOfSatisfying(
                            Fault.class, f -> assertThat(f.code).isEqualTo("OUTPUT_CONTRACT"));
    }

    @Test
    void routingDoesNotMixVersionsOfTheSameSkill() {
        var route = new StudioSpec.Route("lookup@1", List.of("OLT", "设备"));
        assertThat(route.matches("olt-2")).isTrue();
        assertThat(route.matches("其他")).isFalse();
        assertThatThrownBy(
                        () ->
                                agent(
                                                new StudioSpec(
                                                        null,
                                                        null,
                                                        null,
                                                        List.of(
                                                                route,
                                                                new StudioSpec.Route(
                                                                        "lookup@2", null)),
                                                        32,
                                                        128))
                                        .check())
                .isInstanceOf(Fault.class);
    }
}
