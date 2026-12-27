package io.cloudweave.tool;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties("cw.mcp")
public record McpSettings(List<Binding> tools) {
    public record Binding(
            String project,
            String name,
            String description,
            String endpoint,
            String parameter,
            String bearer) {
        @Override
        public String toString() {
            return project + "/" + name;
        }
    }

    public McpSettings {
        tools = tools == null ? List.of() : List.copyOf(tools);
    }
}
