package io.cloudweave.context;

import io.cloudweave.identity.Identities;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.resilience.*;
import io.cloudweave.runtime.Execution;

import org.springframework.ai.chat.messages.*;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Compare only. A remote reply is never returned to the model. */
@Service
record ShadowCheck(
        VikingClient client,
        ShadowCleanup cleanup,
        Identities identities,
        Attempts attempts,
        CircuitPort breaker,
        RegistryPort registry,
        MemoryPlans plans) {
    record Result(String outcome, int ms) {}

    Result compare(Execution e, MemoryProfile profile, List<Message> messages) {
        if (profile == null || profile.mode() != MemoryProfile.Mode.SHADOW)
            return new Result("OFF", 0);
        if (messages.isEmpty()) return new Result("EMPTY", 0);
        long start = System.nanoTime();
        String project = e.actor.project();
        if (!client.allowed(project)) return record(e, "DISABLED", start);
        long available = Duration.between(Instant.now(), e.task.due()).toMillis() - 1500;
        if (available < 250) return record(e, "BUDGET", start);
        long deadline =
                start
                        + TimeUnit.MILLISECONDS.toNanos(
                                Math.min(available, profile.shadowTimeoutMs()));
        var entries =
                messages.stream()
                        .map(
                                m ->
                                        new VikingClient.Entry(
                                                m instanceof UserMessage ? "user" : "assistant",
                                                m.getText()))
                        .toList();
        var policy =
                e.spec.policyRef() == null
                        ? null
                        : registry.resolve(
                                e.actor,
                                RegistryPort.Kind.POLICY,
                                e.spec.policyRef(),
                                ResiliencePolicy.class);
        CircuitPort.Permit permit = null;
        if (policy != null && policy.threshold() > 0) {
            permit =
                    breaker.acquire(
                                    new CircuitPort.Key(
                                            project,
                                            e.spec.policyRef(),
                                            "openviking",
                                            e.spec.memoryRef()))
                            .orElse(null);
            if (permit == null) return record(e, "CIRCUIT", start);
        }
        try {
            String outcome = execute(e, entries, profile.tokenBudget(), deadline);
            if (permit != null) breaker.finish(permit, !outcome.equals("MATCH"), policy);
            return record(e, outcome, start);
        } catch (RuntimeException ex) {
            if (permit != null) breaker.abandon(permit);
            throw ex;
        }
    }

    private String execute(
            Execution e, List<VikingClient.Entry> entries, int budget, long deadline) {
        guard(e);
        UUID id = cleanup.reserve(e.task.run().runId(), e.actor.project());
        String outcome = "MATCH";
        boolean removed;
        try {
            client.compare(id, entries, budget, deadline, () -> guard(e));
        } catch (VikingClient.Failure ex) {
            outcome = ex.reason;
        } finally {
            removed = cleanup.remove(id, deadline);
        }
        if (!removed && outcome.equals("MATCH")) return "CLEANUP_PENDING";
        return outcome;
    }

    private void guard(Execution e) {
        identities.fresh(e.actor);
        plans.resolve(e.actor, e.spec);
        attempts.checkActive(e);
    }

    private Result record(Execution e, String result, long start) {
        int ms = (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        attempts.record(e, "openviking", 0, "SHADOW_" + result, start);
        return new Result(result, ms);
    }
}
