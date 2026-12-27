package io.cloudweave.tool;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.*;

/** Deployment controls network destinations and credentials. No request supplies a URL. */
@ConfigurationProperties("cw.mcp")
public record McpSettings(List<Binding> tools, List<Server> servers) {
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

    public record Server(
            String project,
            String alias,
            String endpoint,
            String bearer,
            Set<String> allowedTools) {
        public Server {
            allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
        }

        @Override
        public String toString() {
            return project + "/" + alias;
        }
    }

    public McpSettings {
        tools = tools == null ? List.of() : List.copyOf(tools);
        servers = servers == null ? List.of() : List.copyOf(servers);
    }
}
