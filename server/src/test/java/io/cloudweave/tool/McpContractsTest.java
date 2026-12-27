package io.cloudweave.tool;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Json;
import io.modelcontextprotocol.spec.McpSchema;

import org.junit.jupiter.api.Test;

import java.util.*;

class McpContractsTest {
    private final Json json = new Json(new ObjectMapper());
    private static final String CONTRACT =
            """
{"name":"ticket","description":"read","annotations":{"readOnlyHint":true,"destructiveHint":false},
"inputSchema":{"type":"object","properties":{"orderId":{"type":"string"}},"required":["orderId"],"additionalProperties":false}}
""";

    @Test
    void onlyReadOnlyRequiredStringParameterIsEligible() {
        var tool = json.read(CONTRACT, McpSchema.Tool.class);
        assertThat(McpContracts.eligible(tool, json, true).orElseThrow().preview().parameter())
                .isEqualTo("orderId");
        for (String s :
                List.of(
                        CONTRACT.replace("readOnlyHint\":true", "readOnlyHint\":false"),
                        CONTRACT.replace("destructiveHint\":false", "destructiveHint\":true"),
                        CONTRACT.replace("string", "number"),
                        CONTRACT.replace("[\"orderId\"]", "[]"),
                        CONTRACT.replace(
                                "additionalProperties\":false", "additionalProperties\":true"))) {
            assertThat(McpContracts.eligible(json.read(s, McpSchema.Tool.class), json, true))
                    .isEmpty();
        }
    }

    @Test
    void serverCredentialsAreNotPartOfDiagnostics() {
        var settings =
                new McpSettings.Server(
                        "alpha", "desk", "https://example.test", "private", Set.of("lookup"));
        assertThat(settings.toString()).isEqualTo("alpha/desk");
        assertThat(McpDirectory.reserved("search_tools")).isTrue();
    }
}
