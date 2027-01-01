package io.cloudweave.skill;

import io.cloudweave.catalog.DiscoveryPlan;
import io.cloudweave.catalog.DiscoveryPlan.Match;
import io.cloudweave.common.Fault;
import io.cloudweave.governance.ExecutionMeter;
import io.cloudweave.identity.*;
import io.cloudweave.model.*;
import io.cloudweave.production.LaunchRulesPort;
import io.cloudweave.resilience.CircuitPort;
import io.cloudweave.runtime.Execution;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;

/** Ranks only supplied, pre-authorized metadata. Never cache a user question or a decision. */
@Component
public final class SemanticRouter {
    public record Candidate(String id, String description, boolean literal) {}

    private record Hit(String id, double score) {}

    private final CandidateVectors cache = new CandidateVectors();
    private final ModelDirectoryPort models;
    private final ExecutionMeter meter;
    private final Identities identities;
    private final CircuitPort breaker;
    private final LaunchRulesPort rules;

    private final io.cloudweave.registry.RegistryPort registry;

    public SemanticRouter(
            ModelDirectoryPort models,
            ExecutionMeter meter,
            Identities identities,
            CircuitPort breaker,
            LaunchRulesPort rules,
            io.cloudweave.registry.RegistryPort registry,
            io.cloudweave.cluster.ClusterRedis redis) {
        this.registry = registry;
        if (redis.vectors()) cache.enable(new SharedVectors(redis));
        this.models = models;
        this.meter = meter;
        this.identities = identities;
        this.breaker = breaker;
        this.rules = rules;
    }

    public void validate(Actor actor, DiscoveryPlan plan) {
        models.target(actor, plan.embeddingRef(), ModelProfile.Kind.EMBEDDING);
    }

    public List<String> select(Execution e, boolean skills, String query, List<Candidate> allowed) {
        if (allowed.isEmpty()) return List.of();
        var plan = e.spec.discovery();
        var mode = plan == null ? Match.KEYWORD : skills ? plan.skills() : plan.tools();
        if (mode == Match.KEYWORD) return literals(allowed, allowed.size());
        int limit = skills ? plan.skillTopK() : plan.toolTopK();
        var origin = skills ? "SKILL_ROUTE" : "TOOL_SEARCH";
        e.step(skills ? "skill.match" : "tool.search");
        var target = models.target(e.actor, plan.embeddingRef(), ModelProfile.Kind.EMBEDDING);
        if (e.task.assessment())
            target = new ModelDirectoryPort.Target(target.profile(), target.client().forAssessment());
        var profile = target.profile();
        var project = e.actor.project();
        var policy = rules.current(project).config().mcp();
        var permit =
                breaker.acquire(
                        new CircuitPort.Key(
                                project, "!discovery", profile.provider(), profile.model()));
        if (permit.isEmpty())
            return fallback(
                    e, allowed, limit, origin, new Fault(503, "DISCOVERY_OPEN", "语义检索服务冷却中"));
        try {
            var q = embed(e, origin, target, query);
            cosine(q, q);
            var texts =
                    allowed.stream()
                            .filter(c -> mode != Match.HYBRID || !c.literal())
                            .map(Candidate::description)
                            .toList();
            var vectors =
                    candidates(
                            e.actor,
                            e.task.run().runId(),
                            origin,
                            target,
                            plan,
                            texts,
                            e::checkActive);
            e.checkActive();
            var ranked = rank(mode, limit, plan.minScore(), q, allowed, vectors::get);
            breaker.finish(permit.get(), false, policy.threshold(), policy.cooldownSeconds());
            return ranked;
        } catch (RuntimeException ex) {
            if (ex instanceof Fault fault
                    && fault.code.equals("EMBEDDING_FAILED")
                    && !Thread.currentThread().isInterrupted()) {
                breaker.finish(permit.get(), true, policy.threshold(), policy.cooldownSeconds());
                return fallback(e, allowed, limit, origin, fault);
            }
            breaker.abandon(permit.get());
            throw ex;
        }
    }

    private Map<String, float[]> candidates(
            Actor a,
            UUID run,
            String origin,
            ModelDirectoryPort.Target target,
            DiscoveryPlan plan,
            List<String> texts,
            Runnable check) {
        // Read through the primary before touching either tier. A stale computation can only
        // finish under its old epoch, including the in-process single-flight key.
        var epoch = registry.epoch(a.project());
        var space = new CandidateVectors.Namespace(a.project(), plan.embeddingRef(), target.profile(), epoch);
        return cache.get(
                space,
                texts,
                plan.batch(),
                batch -> {
                    check.run();
                    identities.fresh(a);
                    return meter.embedBatch(a, run, origin, target, batch);
                });
    }

    public int warm(Actor a, DiscoveryPlan plan, List<String> texts) {
        a.manage();
        var target = models.target(a, plan.embeddingRef(), ModelProfile.Kind.EMBEDDING);
        var profile = target.profile();
        var policy = rules.current(a.project()).config().mcp();
        var permit =
                breaker.acquire(
                                new CircuitPort.Key(
                                        a.project(),
                                        "!discovery",
                                        profile.provider(),
                                        profile.model()))
                        .orElseThrow(() -> new Fault(503, "DISCOVERY_OPEN", "语义检索服务冷却中"));
        try {
            var result = candidates(a, null, "SKILL_WARM", target, plan, texts, () -> {});
            breaker.finish(permit, false, policy.threshold(), policy.cooldownSeconds());
            return result.size();
        } catch (RuntimeException ex) {
            if (ex instanceof Fault f && f.code.equals("EMBEDDING_FAILED"))
                breaker.finish(permit, true, policy.threshold(), policy.cooldownSeconds());
            else breaker.abandon(permit);
            throw ex;
        }
    }

    private float[] embed(Execution e, String origin, ModelDirectoryPort.Target target, String text) {
        e.checkActive();
        identities.fresh(e.actor);
        return meter.embed(e.actor, e.task.run().runId(), origin, target, text);
    }

    private static List<String> fallback(
            Execution e, List<Candidate> options, int limit, String origin, Fault fault) {
        e.checkActive();
        if (!e.spec.discovery().keywordFallback()) throw fault;
        e.diagnostic("fallback", Map.of("origin", origin, "reason", fault.code));
        return literals(options, limit);
    }

    private static List<String> literals(List<Candidate> input, int limit) {
        return input.stream().filter(Candidate::literal).map(Candidate::id).limit(limit).toList();
    }

    // A hybrid literal wins ties against even a perfect cosine. Resolve other ties by stable ID.
    static List<String> rank(
            Match mode,
            int k,
            double min,
            float[] query,
            List<Candidate> options,
            Function<String, float[]> vectors) {
        var hits = new ArrayList<Hit>();
        for (var candidate : options) {
            double score =
                    mode == Match.HYBRID && candidate.literal()
                            ? 2
                            : cosine(query, vectors.apply(candidate.description()));
            if (score >= min) hits.add(new Hit(candidate.id(), score));
        }
        return hits.stream()
                .sorted(Comparator.comparingDouble(Hit::score).reversed().thenComparing(Hit::id))
                .limit(k)
                .map(Hit::id)
                .toList();
    }

    static double cosine(float[] a, float[] b) {
        if (a.length != b.length) throw Fault.invalid("向量维度不一致");
        double dot = 0, x = 0, y = 0;
        for (int i = 0; i < a.length; i++) {
            double u = a[i], v = b[i];
            dot += u * v;
            x += u * u;
            y += v * v;
        }
        double score = dot / Math.sqrt(x * y);
        if (!Double.isFinite(score)) throw new Fault(502, "EMBEDDING_REJECTED", "无效检索向量");
        return Math.min(1, score);
    }
}
