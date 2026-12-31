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
    private io.cloudweave.skill.SkillProfile skill;

    public io.cloudweave.skill.SkillProfile skill() {
        return skill;
    }

    void selected(io.cloudweave.skill.SkillProfile selected) {
        skill = selected;
    }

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

    private final Set<String> completedTools = new LinkedHashSet<>();

    List<String> learningPath() {
        if (spec.studio() == null || spec.studio().learning() == null) return null;
        var path = completedTools.stream().filter(spec.tools()::contains).toList();
        return path.isEmpty() ? null : path;
    }

    public boolean hasToolResult() {
        return !completedTools.isEmpty();
    }

    public boolean completed(String tool) {
        return completedTools.contains(tool);
    }

    public void diagnostic(String phase, Map<String, ?> data) {
        if ((spec.studio() != null || (task != null && task.evaluation()))
                && actor != null
                && actor.admin()) events.accept("studio." + phase, data);
    }

    public void toolReturned(String name) {
        // Only an observed return, never tool arguments, output or the model's private reasoning.
        events.accept("tool.returned", Map.of("step", attempts, "name", name));
        diagnostic("tool", Map.of("name", name));
        completedTools.add(name);
    }

    public void requireTools() {
        if (!completedTools.containsAll(spec.requiredTools()))
            throw new Fault(422, "TOOL_REQUIRED", "缺少必需的工具结果，回答未放行");
    }

    private final BiConsumer<String, Map<String, ?>> events;
    private int attempts;
    private io.cloudweave.governance.Quota quota = io.cloudweave.governance.Quota.defaults();
    private int consecutiveFailures, shortDecisions;

    // Only non-terminal decisions may indicate a stalled loop. A short final answer may be correct.
    public void toolDecision(int outputTokens) {
        shortDecisions = outputTokens < quota.lowOutputTokens() ? shortDecisions + 1 : 0;
        if (shortDecisions >= 3) throw new Fault(422, "LOW_PROGRESS", "连续三次工具决策输出过短，已在派发前停止");
    }

    void configure(io.cloudweave.governance.Quota q) {
        quota = q;
    }

    /** The immutable project quota captured by the worker for this run. */
    public io.cloudweave.governance.Quota quota() {
        return quota;
    }

    public int minimum() {
        return quota.minAnswerChars();
    }

    public void success() {
        consecutiveFailures = 0;
    }

    public void failedAttempt() {
        if (++consecutiveFailures >= quota.consecutiveFailLimit())
            throw new Fault(422, "FAILURE_LIMIT", "连续调用失败达到上限");
    }

    public Execution(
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
        if (++attempts > quota.maxSteps()) throw new Fault(422, "BUDGET_LIMIT", "步骤超出预算");
        int percent = attempts * 100 / quota.maxSteps();
        events.accept(
                "step.started",
                Map.of(
                        "kind",
                        kind,
                        "step",
                        attempts,
                        "limit",
                        quota.maxSteps(),
                        "pressure",
                        percent >= 90 ? "FINAL" : percent >= 70 ? "WARN" : "NORMAL"));
        if (percent >= 70
                && kind.equals("generation")
                && !messages.isEmpty()
                && messages.getFirst() instanceof SystemMessage system)
            messages.set(
                    0,
                    new SystemMessage(
                            system.getText()
                                    + "\n当前为第 "
                                    + attempts
                                    + " 步，上限 "
                                    + quota.maxSteps()
                                    + " 步，请尽快收束，仍须满足工具及证据要求。"));
    }

    public void verifyOutput() {
        if (spec.structured()) {
            spec.studio().verify(answer);
            events.accept("answer.delta", Map.of("text", answer));
        }
    }

    public void thinking(String text) {
        checkActive();
        events.accept(ReasoningWindow.KIND, Map.of("step", attempts, "text", text));
    }

    public void delta(String text) {
        if (!spec.structured()) events.accept("answer.delta", Map.of("text", text));
    }
}
