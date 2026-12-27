package io.cloudweave.tool;

import io.cloudweave.common.*;
import io.cloudweave.production.LaunchRules;
import io.cloudweave.resilience.CircuitBreaker;
import io.cloudweave.tool.McpContracts.*;
import io.modelcontextprotocol.client.*;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;

import org.springframework.stereotype.Component;

import java.net.*;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

/**
 * One session per operation. Retry connection/discovery only. A dispatched call is never replayed.
 */
@Component
class ReadOnlyMcp {
    private final Json json;

    private final CircuitBreaker breaker;
    private final LaunchRules rules;

    ReadOnlyMcp(Json json, CircuitBreaker breaker, LaunchRules rules) {
        this.breaker = breaker;
        this.rules = rules;
        this.json = json;
    }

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

    private McpSyncClient connect(String address, String bearer) {
        URI uri = endpoint(address);
        var transport =
                HttpClientStreamableHttpTransport.builder(
                                uri.getScheme() + "://" + uri.getRawAuthority())
                        .endpoint(uri.getRawPath().isEmpty() ? "/mcp" : uri.getRawPath())
                        .customizeClient(b -> b.followRedirects(HttpClient.Redirect.NEVER))
                        .customizeRequest(
                                b -> {
                                    if (bearer != null && !bearer.isBlank())
                                        b.header("Authorization", "Bearer " + bearer);
                                })
                        .connectTimeout(Duration.ofSeconds(4))
                        .openConnectionOnStartup(false)
                        .resumableStreams(false)
                        .build();
        return McpClient.sync(transport)
                .initializationTimeout(Duration.ofSeconds(6))
                .requestTimeout(Duration.ofSeconds(10))
                .enableCallToolSchemaCaching(false)
                .build();
    }

    List<Verified> discover(McpSettings.Server s) {
        try (var client = connect(s.endpoint(), s.bearer())) {
            return list(client, s.allowedTools(), true);
        } catch (Fault e) {
            throw e;
        } catch (RuntimeException e) {
            throw unavailable();
        }
    }

    private List<Verified> list(McpSyncClient client, Set<String> allowed, boolean strict) {
        client.initialize();
        var seen = new HashSet<String>();
        var cursors = new HashSet<String>();
        var results = new ArrayList<Verified>();
        String cursor = null;
        do {
            var page = client.listTools(cursor);
            for (var tool : page.tools()) {
                if (!seen.add(tool.name()) || seen.size() > 512) throw invalidPage();
                if (allowed.contains(tool.name()))
                    McpContracts.eligible(tool, json, strict).ifPresent(results::add);
            }
            cursor = page.nextCursor();
            if (cursor != null
                    && (cursor.isBlank()
                            || cursor.length() > 1024
                            || !cursors.add(cursor)
                            || cursors.size() >= 16)) throw invalidPage();
        } while (cursor != null);
        return results;
    }

    private Fault invalidPage() {
        return new Fault(502, "MCP_DISCOVERY", "工具列表存在重名、异常游标或超过发现上限");
    }

    private Fault unavailable() {
        return new Fault(502, "MCP_UNAVAILABLE", "远程工具暂不可用，请核对连接和服务状态");
    }

    String execute(Target target, String value, Runnable beforeCall) {
        String project = target.binding().project();
        var policy = rules.current(project).config().mcp();
        var key =
                new CircuitBreaker.Key(
                        project,
                        "!mcp",
                        target.contract() == null ? "fixed" : "registered",
                        target.server());
        var permit =
                breaker.acquire(key)
                        .orElseThrow(() -> new Fault(503, "MCP_CIRCUIT_OPEN", "远程工具服务冷却中"));
        String result;
        try {
            result = invoke(target, value, beforeCall);
        } catch (RuntimeException ex) {
            // Reconnect happens inside invoke. Contract, business and access failures are not
            // outages.
            if (ex instanceof Fault f
                    && f.code.equals("MCP_UNAVAILABLE")
                    && !Thread.currentThread().isInterrupted())
                breaker.finish(permit, true, policy.threshold(), policy.cooldownSeconds());
            else breaker.abandon(permit);
            throw ex;
        }
        breaker.finish(permit, false, policy.threshold(), policy.cooldownSeconds());
        return result;
    }

    private String invoke(Target target, String value, Runnable beforeCall) {
        var b = target.binding();
        for (int attempt = 0; ; attempt++) {
            boolean dispatched = false;
            try (var client = connect(b.endpoint(), b.bearer())) {
                var tools = list(client, Set.of(target.remote()), target.contract() != null);
                var verified = tools.stream().findFirst().orElseThrow(Fault::forbidden);
                if (!b.parameter().equals(verified.preview().parameter())
                        || (target.contract() != null
                                && !target.contract().equals(verified.contract())))
                    throw Fault.conflict("远程工具定义已改变，请重新审核");
                beforeCall.run();
                dispatched = true;
                var result =
                        client.callTool(
                                new McpSchema.CallToolRequest(
                                        target.remote(), Map.of(b.parameter(), value)));
                if (Boolean.TRUE.equals(result.isError()))
                    throw new Fault(502, "MCP_ERROR", "远程工具返回错误");
                String content =
                        result.content().stream()
                                .filter(McpSchema.TextContent.class::isInstance)
                                .map(McpSchema.TextContent.class::cast)
                                .map(McpSchema.TextContent::text)
                                .collect(Collectors.joining("\n"));
                if (content.isBlank() || content.length() > target.maxChars())
                    throw new Fault(502, "TOOL_OUTPUT", "工具返回为空或超过上限");
                return content;
            } catch (Fault ex) {
                throw ex;
            } catch (RuntimeException failure) {
                if (dispatched
                        || attempt > 0
                        || !target.reconnect()
                        || !transientFailure(failure)
                        || Thread.currentThread().isInterrupted()) throw unavailable();
                beforeCall.run();
            }
        }
    }

    private boolean transientFailure(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof java.io.IOException
                    || t instanceof java.util.concurrent.TimeoutException) return true;
        }
        return false;
    }
}
