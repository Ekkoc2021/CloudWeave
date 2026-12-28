package io.cloudweave.tool;

import io.cloudweave.common.*;
import io.cloudweave.identity.Rights;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.*;
import java.util.function.Function;

/** Generate the schema and validate the actual arguments from the same local contract. */
record ToolCallbacks(Json json) {
    ToolCallback bound(
            McpContracts.Target target,
            com.fasterxml.jackson.databind.JsonNode expected,
            Function<com.fasterxml.jackson.databind.JsonNode, String> handler) {
        var meta =
                ToolDefinition.builder()
                        .name(target.binding().name())
                        .description(target.binding().description())
                        .inputSchema(json.write(target.schema()))
                        .build();
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() {
                return meta;
            }

            public String call(String args) {
                var values = ContractSchema.parse(args);
                ContractSchema.validate(target.schema(), values, "tool");
                if (!values.equals(expected)) throw Fault.forbidden();
                return handler.apply(expected);
            }
        };
    }

    private boolean validArgument(String name, String value) {
        return name.equals("search_tools")
                ? !value.isBlank() && value.length() <= 128
                : Rights.validValue(value);
    }

    ToolCallback create(
            String name, String description, String arg, Function<String, String> handler) {
        var properties =
                arg == null ? Map.of() : Map.of(arg, Map.of("type", "string", "maxLength", 128));
        String schema =
                json.write(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                properties,
                                "additionalProperties",
                                false,
                                "required",
                                arg == null ? List.of() : List.of(arg)));
        ToolDefinition meta =
                ToolDefinition.builder()
                        .name(name)
                        .description(description)
                        .inputSchema(schema)
                        .build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return meta;
            }

            @Override
            public String call(String args) {
                try {
                    var node = json.mapper().readTree(args);
                    if (!node.isObject()
                            || node.size() != properties.size()
                            || (arg != null
                                    && (!node.path(arg).isTextual()
                                            || !validArgument(name, node.get(arg).asText()))))
                        throw Fault.invalid("工具参数不匹配");
                    return handler.apply(arg == null ? "" : node.get(arg).asText());
                } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                    throw Fault.invalid("工具参数无法解析");
                }
            }
        };
    }
}
