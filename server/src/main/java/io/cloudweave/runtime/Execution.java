package io.cloudweave.runtime;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.springframework.ai.chat.messages.*;

import java.time.Instant;
import java.util.*;
import java.util.function.BiConsumer;

/** Request state is held only for the lifetime of this invocation. */
public final class Execution {
    public final Run.Task task;
    public final Actor actor;
    public final AgentSpec spec;
    public final List<Message> messages = new ArrayList<>();
    public List<Run.Citation> citations = List.of();
    public String answer;
    private String lastModel;

    public void rememberModel(String ref) {
        lastModel = ref;
    }

    public String lastModel() {
        return lastModel;
    }

    private Set<String> discovered = Set.of();

    public void discovered(Collection<String> names) {
        discovered = Set.copyOf(names);
    }

    public boolean visible(String name) {
        return discovered.contains(name);
    }

    private final Set<String> completedTools = new HashSet<>();

    public boolean hasToolResult() {
        return !completedTools.isEmpty();
    }

    public boolean completed(String tool) {
        return completedTools.contains(tool);
    }

    public void toolReturned(String name) {
        completedTools.add(name);
    }

    public void requireTools() {
        if (!completedTools.containsAll(spec.requiredTools()))
            throw new Fault(422, "TOOL_REQUIRED", "缺少必需的工具结果，回答未放行");
    }

    private final BiConsumer<String, Map<String, ?>> events;
    private int attempts;

    Execution(
            Run.Task task, Actor actor, AgentSpec spec, BiConsumer<String, Map<String, ?>> events) {
        this.task = task;
        this.actor = actor;
        this.spec = spec;
        this.events = events;
    }

    public void checkActive() {
        if (Thread.currentThread().isInterrupted() || Instant.now().isAfter(task.due()))
            throw new Fault(504, "TIMEOUT", "执行超时");
    }

    public void step(String kind) {
        checkActive();
        if (++attempts > 10) throw new Fault(422, "BUDGET_LIMIT", "步骤超出预算");
        events.accept("step.started", Map.of("kind", kind));
    }

    public void delta(String text) {
        events.accept("answer.delta", Map.of("text", text));
    }
}
