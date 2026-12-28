package io.cloudweave.tool;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.*;
import io.modelcontextprotocol.spec.McpSchema;

import jakarta.validation.constraints.*;

import java.util.*;

/** Only a required, deployment-approved string field can identify the protected business object. */
final class McpContracts {
    private McpContracts() {}

    enum Status {
        PENDING,
        APPROVED,
        REJECTED,
        REVOKED
    }

    record Proposal(
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9]{0,19}") String server,
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9_-]{0,42}") String remote,
            @NotBlank @Size(min = 4, max = 180) String purpose,
            @NotBlank @Size(min = 3, max = 160) String exclusion,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,128}") String example,
            @Min(64) @Max(4000) int maxChars,
            @NotNull Boolean reconnect) {
        String alias() {
            return server + "_" + remote;
        }

        String description(String argument) {
            return purpose
                    + "。不适用于"
                    + exclusion
                    + "。"
                    + argument
                    + " 为 1–128 位字母、数字、点、横线或下划线，例如 "
                    + example
                    + "。最多返回 "
                    + maxChars
                    + " 字符。";
        }
    }

    record Decision(@NotNull Status status, @NotBlank @Size(max = 300) String reason) {}

    record Preview(String remote, String parameter, String description, JsonNode schema) {}

    record Verified(Preview preview, JsonNode contract) {}

    record Target(
            McpSettings.Binding binding,
            String remote,
            int maxChars,
            boolean reconnect,
            JsonNode contract,
            String server) {
        JsonNode schema() {
            return contract == null ? null : contract.path("inputSchema");
        }

        boolean http() {
            return contract != null && contract.has("http");
        }

        static Target fixed(McpSettings.Binding b) {
            return new Target(b, b.name(), 4000, false, null, b.name());
        }
    }

    static Optional<Verified> eligible(McpSchema.Tool tool, Json json, boolean strict) {
        var schema = tool.inputSchema();
        if (tool.annotations() == null
                || !Boolean.TRUE.equals(tool.annotations().readOnlyHint())
                || Boolean.TRUE.equals(tool.annotations().destructiveHint())
                || schema == null
                || !"object".equals(schema.type())
                || schema.properties() == null
                || schema.properties().isEmpty()
                || schema.properties().size() > 32
                || (!strict && schema.properties().size() != 1)) return Optional.empty();
        var contract = json.mapper().<JsonNode>valueToTree(tool);
        var input = contract.path("inputSchema");
        var arg = schema.properties().keySet().iterator().next();
        if (strict) {
            if (!Boolean.FALSE.equals(tool.annotations().destructiveHint())
                    || !tool.name().matches("[a-z][a-z0-9_-]{0,42}")) return Optional.empty();
            try {
                ContractSchema.check(input);
            } catch (Fault bad) {
                return Optional.empty();
            }
            arg =
                    ContractSchema.names(input).stream()
                            .filter(name -> objectKey(input, name))
                            .sorted()
                            .findFirst()
                            .orElse(null);
            if (arg == null) return Optional.empty();
        } else if (!"string".equals(input.path("properties").path(arg).path("type").asText()))
            return Optional.empty();
        var label = Objects.toString(tool.description(), "");
        return Optional.of(
                new Verified(
                        new Preview(
                                tool.name(),
                                arg,
                                label.substring(0, Math.min(256, label.length())),
                                input),
                        contract));
    }

    static boolean objectKey(JsonNode schema, String name) {
        if (!"string".equals(schema.path("properties").path(name).path("type").asText()))
            return false;
        for (var required : schema.path("required"))
            if (name.equals(required.asText())) return true;
        return false;
    }
}
