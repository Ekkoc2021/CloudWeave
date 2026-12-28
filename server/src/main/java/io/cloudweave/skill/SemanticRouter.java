package io.cloudweave.skill;

import io.cloudweave.catalog.DiscoveryPlan;
import io.cloudweave.catalog.DiscoveryPlan.Match;
import io.cloudweave.common.Fault;
import io.cloudweave.governance.InferenceMeter;
import io.cloudweave.identity.*;
import io.cloudweave.model.*;
import io.cloudweave.production.LaunchRules;
import io.cloudweave.resilience.CircuitBreaker;
import io.cloudweave.runtime.Execution;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;

/** Ranks only supplied, pre-authorized metadata. Never cache a user question or a decision. */
@Component
public final class SemanticRouter {
    public record Candidate(String id, String description, boolean literal) {}

    private record Hit(String id, double score) {}

    private record Key(String project, String model, ModelProfile profile, String description) {}

    private final Map<Key, float[]> cache =
            Collections.synchronizedMap(
                    new LinkedHashMap<>(256, .75f, true) {
                        protected boolean removeEldestEntry(Map.Entry<Key, float[]> eldest) {
                            return size() > 512;
                        }
                    });
    private final ModelDirectory models;
    private final InferenceMeter meter;
    private final Identities identities;
    private final CircuitBreaker breaker;
    private final LaunchRules rules;

    public SemanticRouter(
            ModelDirectory models,
            InferenceMeter meter,
            Identities identities,
            CircuitBreaker breaker,
            LaunchRules rules) {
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
        var profile = target.profile();
        var project = e.actor.project();
        var policy = rules.current(project).config().mcp();
        var permit =
                breaker.acquire(
                        new CircuitBreaker.Key(
                                project, "!discovery", profile.provider(), profile.model()));
        if (permit.isEmpty())
            return fallback(
                    e, allowed, limit, origin, new Fault(503, "DISCOVERY_OPEN", "语义检索服务冷却中"));
        try {
            var q = embed(e, origin, target, query);
            cosine(q, q);
            var ranked =
                    rank(
                            mode,
                            limit,
                            plan.minScore(),
                            q,
                            allowed,
                            text -> {
                                Key k = new Key(project, plan.embeddingRef(), profile, text);
                                var vector = cache.get(k);
                                if (vector == null) {
                                    vector = embed(e, origin, target, text);
                                    cosine(q, vector);
                                    cache.put(k, vector);
                                }
                                return vector;
                            });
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

    private float[] embed(Execution e, String origin, ModelDirectory.Target target, String text) {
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
