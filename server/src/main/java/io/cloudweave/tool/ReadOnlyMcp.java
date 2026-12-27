package io.cloudweave.tool;

import io.cloudweave.common.Fault;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

/** Each binding represents an approved project-level service, never a personal credential. */
@Component
class ReadOnlyMcp {
    static URI endpoint(String address) {
        URI endpoint = URI.create(address);
        boolean local =
                "127.0.0.1".equals(endpoint.getHost()) && "http".equals(endpoint.getScheme());
        if (endpoint.getHost() == null
                || !(local || "https".equals(endpoint.getScheme()))
                || endpoint.getRawUserInfo() != null
                || endpoint.getQuery() != null
                || endpoint.getFragment() != null) throw Fault.invalid("MCP 地址要求 HTTPS，禁止内嵌凭证及查询串");
        return endpoint;
    }

    String execute(McpSettings.Binding binding, String value) {
        URI uri = endpoint(binding.endpoint());
        var transport =
                HttpClientStreamableHttpTransport.builder(
                                uri.getScheme() + "://" + uri.getRawAuthority())
                        .endpoint(uri.getRawPath().isEmpty() ? "/mcp" : uri.getRawPath())
                        .customizeClient(b -> b.followRedirects(HttpClient.Redirect.NEVER))
                        .customizeRequest(
                                b -> {
                                    if (binding.bearer() != null && !binding.bearer().isBlank())
                                        b.header("Authorization", "Bearer " + binding.bearer());
                                })
                        .connectTimeout(Duration.ofSeconds(4))
                        .openConnectionOnStartup(false)
                        .resumableStreams(false)
                        .build();
        try (var client =
                McpClient.sync(transport)
                        .initializationTimeout(Duration.ofSeconds(6))
                        .requestTimeout(Duration.ofSeconds(10))
                        .enableCallToolSchemaCaching(false)
                        .build()) {
            client.initialize();
            var tool =
                    client.listTools().tools().stream()
                            .filter(t -> t.name().equals(binding.name()))
                            .findFirst()
                            .orElseThrow(Fault::missing);
            var schema = tool.inputSchema();
            if (tool.annotations() == null
                    || !Boolean.TRUE.equals(tool.annotations().readOnlyHint())
                    || schema == null
                    || !"object".equals(schema.type())
                    || schema.properties() == null
                    || !schema.properties().keySet().equals(Set.of(binding.parameter()))
                    || !(schema.properties().get(binding.parameter()) instanceof Map<?, ?> property)
                    || !"string".equals(property.get("type"))) throw Fault.forbidden();
            var result =
                    client.callTool(
                            new McpSchema.CallToolRequest(
                                    binding.name(), Map.of(binding.parameter(), value)));
            if (Boolean.TRUE.equals(result.isError()))
                throw new Fault(502, "MCP_ERROR", "远程工具返回错误");
            String content =
                    result.content().stream()
                            .filter(McpSchema.TextContent.class::isInstance)
                            .map(McpSchema.TextContent.class::cast)
                            .map(McpSchema.TextContent::text)
                            .collect(Collectors.joining("\n"));
            if (content.isBlank() || content.length() > 4000)
                throw new Fault(502, "TOOL_OUTPUT", "工具返回为空或超过上限");
            return content;
        } catch (Fault ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new Fault(502, "MCP_UNAVAILABLE", "远程工具暂不可用");
        }
    }
}
