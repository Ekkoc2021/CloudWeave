package io.cloudweave.model;

import io.cloudweave.catalog.*;
import io.cloudweave.common.Fault;
import io.cloudweave.governance.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.resilience.*;
import io.cloudweave.runtime.Execution;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.*;

@Service
public class ChatGateway implements ReleaseCheck {
    private final ModelDirectoryPort directory;
    private final RegistryPort registry;
    private final Identities identities;
    private final io.cloudweave.knowledge.RetrievalPlansPort plans;
    private final io.cloudweave.context.MemoryPlans memory;
    private final ToolInputContract capabilities;
    private final Attempts attempts;
    private final CircuitPort breaker;
    private final ExecutionMeter meter;
    private final FaqRouting faq;
    private static final ResiliencePolicy DIRECT =
            new ResiliencePolicy("direct", 1, 20, 20, 0, 1, Set.of(), List.of(), false);

    ChatGateway(
            ModelDirectoryPort directory,
            RegistryPort registry,
            Identities identities,
            io.cloudweave.knowledge.RetrievalPlansPort plans,
            io.cloudweave.context.MemoryPlans memory,
            ToolInputContract capabilities,
            Attempts attempts,
            CircuitPort breaker,
            ExecutionMeter meter,
            FaqRouting faq) {
        this.faq = faq;
        this.meter = meter;
        this.directory = directory;
        this.identities = identities;
        this.plans = plans;
        this.memory = memory;
        this.capabilities = capabilities;
        this.registry = registry;
        this.attempts = attempts;
        this.breaker = breaker;
    }

    private ResiliencePolicy policy(Actor actor, AgentSpec spec) {
        return spec.policyRef() == null
                ? null
                : registry.resolve(
                        actor, RegistryPort.Kind.POLICY, spec.policyRef(), ResiliencePolicy.class);
    }

    public boolean keywordFallback(Execution e) {
        var policy = policy(e.actor, e.spec);
        return policy != null && policy.keywordFallback();
    }

    public void recordRetrievalFallback(Execution e, String outcome) {
        identities.fresh(e.actor);
        plans.verify(e.actor, e.spec);
        memory.resolve(e.actor, e.spec);
        capabilities.verify(e.actor, e.task.run().agentKey(), e.spec);
        attempts.checkActive(e);
        attempts.record(
                e,
                outcome.equals("KEYWORD_ONLY") ? "embedding" : "rerank",
                0,
                outcome,
                System.nanoTime());
    }

    @Override
    public void validate(Actor actor, AgentSpec spec) {
        var seen = new HashSet<String>();
        for (String ref : route(spec, policy(actor, spec))) {
            var profile = resolve(actor, spec, ref).profile();
            if (!seen.add(profile.provider() + "/" + profile.model()))
                throw Fault.invalid("主备模型不能重复指向同一服务和模型");
        }
    }

    private List<String> route(AgentSpec spec, ResiliencePolicy policy) {
        var route = new ArrayList<String>();
        route.add(spec.modelRef());
        if (policy != null) route.addAll(policy.fallbacks());
        return route;
    }

    private ModelDirectoryPort.Target resolve(Actor actor, AgentSpec spec, String ref) {
        var target = directory.target(actor, ref, ModelProfile.Kind.CHAT);
        if (spec.usesTools() && !target.profile().tools()) throw Fault.invalid("所选对话模型未声明工具能力");
        return target;
    }

    public String stream(Execution e, Consumer<String> delta) {
        var emitted = new AtomicBoolean();
        var policy = Optional.ofNullable(policy(e.actor, e.spec)).orElse(DIRECT);
        var route = route(e.spec, policy);
        int tokens = TokenCount.estimate(e.messages, List.of());
        var choice = select(e, route, tokens);
        if (choice != null && faq.hit(choice)) {
            long start = System.nanoTime();
            checkAccess(e);
            validateLength(e, choice.approved());
            attempts.record(e, choice.model(), 0, "FAQ_HIT", start);
            e.rememberModel(choice.model());
            e.success();
            delta.accept(choice.approved());
            return choice.approved();
        }
        String text = invoke(
                e,
                client -> {
                    var answer = client.stream(e.messages, answerGate(e.minimum(), emitted, delta));
                    validateLength(e, answer);
                    return answer;
                },
                emitted,
                policy, route, tokens);
        faq.confirm(choice, e.lastModel(), text);
        return text;
    }

    private FaqRouting.Choice select(Execution e, List<String> route, int tokens) {
        var intent = faq.match(e);
        if (intent == null) return null;
        long start = System.nanoTime();
        checkAccess(e);
        var choice = faq.choose(e, intent, route, tokens, ref -> resolve(e.actor, e.spec, ref).profile());
        if (choice != null && choice.preferred()) {
            route.remove(choice.model());
            route.addFirst(choice.model());
            attempts.record(e, choice.model(), 0, "FAQ_ROUTE", start);
        }
        return choice;
    }

    private void checkAccess(Execution e) {
        identities.fresh(e.actor);
        plans.verify(e.actor, e.spec);
        memory.resolve(e.actor, e.spec);
        capabilities.verify(e.actor, e.task.run().agentKey(), e.spec);
        attempts.checkActive(e);
    }

    // Seeing provider notes closes the retry window but never satisfies the answer minimum.
    static Consumer<String> answerGate(int minimum, AtomicBoolean emitted, Consumer<String> delta) {
        return new Consumer<>() {
            private final StringBuilder prefix = new StringBuilder();
            private boolean started;

            @Override
            public void accept(String text) {
                if (started) {
                    delta.accept(text);
                    return;
                }
                prefix.append(text);
                String pending = prefix.toString().strip();
                if (pending.codePointCount(0, pending.length()) >= minimum) {
                    started = true;
                    emitted.set(true);
                    delta.accept(prefix.toString());
                }
            }
        };
    }

    private static void validateLength(Execution e, String text) {
        String body = text == null ? "" : text.strip();
        if (body.codePointCount(0, body.length()) < e.minimum())
            throw new Fault(502, "LOW_OUTPUT", "模型输出少于项目要求");
    }

    public AssistantMessage decide(Execution e, List<ToolCallback> tools) {
        var policy = Optional.ofNullable(policy(e.actor, e.spec)).orElse(DIRECT);
        return invoke(
                e,
                client -> {
                    var message = client.decide(e.messages, tools);
                    if (!message.hasToolCalls()
                            && (message.getText() == null || message.getText().isBlank()))
                        throw new Fault(502, "EMPTY_RESPONSE", "模型未返回正文或工具请求");
                    if (!message.hasToolCalls()) validateLength(e, message.getText());
                    return message;
                },
                new AtomicBoolean(),
                policy, route(e.spec, policy), TokenCount.estimate(e.messages, tools));
    }

    private <T> T invoke(
            Execution e,
            Function<ModelPort, T> operation,
            AtomicBoolean emitted,
            ResiliencePolicy policy, List<String> route, int tokens) {
        BillingPort.Reservation denied = null;
        Fault last = new Fault(503, "CIRCUIT_OPEN", "所有可用线路仍处于冷却期");
        for (String ref : route) {
            if (e.hasToolResult() && !Objects.equals(e.lastModel(), ref)) continue;
            for (int i = 1; i <= policy.attempts(); i++) {
                checkAccess(e);
                var target = resolve(e.actor, e.spec, ref);
                var key =
                        new CircuitPort.Key(
                                e.actor.project(),
                                e.spec.policyRef(),
                                target.profile().provider(),
                                target.profile().model());
                var permit = policy.threshold() > 0 ? breaker.acquire(key).orElse(null) : null;
                long start = System.nanoTime();
                if (policy.threshold() > 0 && permit == null) {
                    attempts.record(e, ref, 0, "CIRCUIT_OPEN", start);
                    break;
                }

                BillingPort.Reservation ticket;
                try {
                    ticket =
                            meter.book(
                                    e.actor,
                                    e.task.run().runId(),
                                    "CHAT",
                                    target.profile(),
                                    tokens,
                                    denied);
                } catch (RuntimeException unavailable) {
                    if (permit != null) breaker.abandon(permit);
                    throw unavailable;
                }
                if (ticket.denial() != null) {
                    if (permit != null) breaker.abandon(permit);
                    last = MeasuredCall.rejection(ticket);
                    attempts.record(e, ref, 0, ticket.denial(), start);
                    if (!ticket.downgrade()
                            || "PRICE_MISSING".equals(ticket.denial())
                            || emitted.get()
                            || e.hasToolResult()) throw last;
                    if (denied == null) denied = ticket;
                    break;
                }
                T result;
                try {
                    var client = target.client();
                    if (e.task.assessment()) client = client.forAssessment();
                    if (target.profile().thinking()
                            && !e.task.assessment()
                            && e.spec.outputPolicy().forCaller(e.actor).reasoningEnabled()) {
                        client =
                                client.withThinking(
                                        part -> {
                                            emitted.set(true);
                                            e.thinking(part);
                                        });
                    }
                    result = meter.call(ticket, client, operation);
                } catch (RuntimeException failure) {
                    interrupted(e, ref, i, permit, start);
                    var problem = ProviderErrors.classify(failure);
                    last = problem.fault();
                    // A shared cooldown retains the actual cause. Never retry a cooling group here.
                    boolean cooling = "MODEL_POOL_COOLING".equals(last.code);
                    boolean recoverable =
                            problem.reason() != null && policy.retryOn().contains(problem.reason());
                    if (permit != null) breaker.finish(permit, recoverable, policy);
                    attempts.record(e, ref, i, last.code, start);
                    // Never replay a partly emitted answer or a tool-bearing exchange on another
                    // provider.
                    if (!recoverable || emitted.get() || e.hasToolResult()) throw last;
                    if (cooling) break;
                    e.failedAttempt();
                    if (i == policy.attempts() || !backoff(e, policy, i, problem.delayMs())) break;
                    continue;
                }
                interrupted(e, ref, i, permit, start);
                if (permit != null) breaker.finish(permit, false, policy);
                attempts.record(e, ref, i, "OK", start);
                e.success();
                e.rememberModel(ref);
                return result;
            }
        }
        throw last;
    }

    // JDBC on a virtual thread closes sockets when the interrupt flag is set.
    // Consume it at this boundary, persist an abort, then exit directly to Worker.
    private void interrupted(
            Execution e, String ref, int attempt, CircuitPort.Permit permit, long start) {
        if (!Thread.interrupted()) return;
        if (permit != null) breaker.abandon(permit);
        attempts.record(e, ref, attempt, "ABORTED", start);
        throw new Fault(409, "RUN_STOPPED", "模型调用已停止");
    }

    private boolean backoff(Execution e, ResiliencePolicy p, int i, long hint) {
        long delay = Math.min(p.maxWaitMs(), (long) p.backoffMs() << (i - 1));
        long jitter = ThreadLocalRandom.current().nextLong(1 + delay / 5);
        long millis = Math.max(hint, delay - jitter);
        if (millis > p.maxWaitMs() || Instant.now().plusMillis(millis).isAfter(e.task.due()))
            return false;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Fault(409, "RUN_STOPPED", "等待已中止");
        }
        return true;
    }
}
