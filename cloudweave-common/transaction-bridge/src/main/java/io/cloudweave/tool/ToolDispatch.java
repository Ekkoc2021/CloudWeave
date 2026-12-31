package io.cloudweave.tool;

import io.cloudweave.common.*;
import io.cloudweave.production.LaunchRules;
import io.cloudweave.resilience.CircuitBreaker;
import io.cloudweave.tool.McpContracts.Target;

import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;

/** Both read-only transports share the project policy, but never a breaker key. */
@Component
record ToolDispatch(
        Json json,
        ReadOnlyMcp mcp,
        HttpTools http,
        CircuitBreaker breaker,
        LaunchRules rules,
        InvocationFence fence) {
    String execute(UUID run, Target target, String value, Runnable beforeCall) {
        return execute(
                run,
                target,
                json.mapper().createObjectNode().put(target.binding().parameter(), value),
                beforeCall);
    }

    String execute(
            UUID run,
            Target target,
            com.fasterxml.jackson.databind.JsonNode value,
            Runnable beforeCall) {
        String project = target.binding().project();
        var policy = rules.current(project).config().mcp();
        var key =
                new CircuitBreaker.Key(
                        project,
                        target.http() ? "!http" : "!mcp",
                        target.contract() == null ? "fixed" : "registered",
                        target.server());
        var permit =
                breaker.acquire(key)
                        .orElseThrow(
                                () ->
                                        new Fault(
                                                503,
                                                target.http()
                                                        ? "HTTP_CIRCUIT_OPEN"
                                                        : "MCP_CIRCUIT_OPEN",
                                                "远程工具服务冷却中"));
        String result;
        try {
            Runnable authorize = () -> fence.beforeSend(run, target, value, beforeCall);
            result =
                    target.http()
                            ? http.execute(run, target, value, authorize)
                            : mcp.invoke(target, value, authorize, beforeCall);
        } catch (RuntimeException ex) {
            // Reconnect happens inside invoke. Contract, business and access failures are not
            // outages.
            if (ex instanceof Fault f
                    && Set.of("MCP_UNAVAILABLE", "HTTP_UNAVAILABLE").contains(f.code)
                    && !Thread.currentThread().isInterrupted())
                breaker.finish(permit, true, policy.threshold(), policy.cooldownSeconds());
            else breaker.abandon(permit);
            throw ex;
        }
        breaker.finish(permit, false, policy.threshold(), policy.cooldownSeconds());
        return result;
    }
}
