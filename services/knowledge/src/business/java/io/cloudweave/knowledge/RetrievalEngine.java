package io.cloudweave.knowledge;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.knowledge.Knowledge.*;
import io.cloudweave.knowledge.KnowledgePort.Source;
import io.cloudweave.knowledge.RetrievalProfile.Mode;
import io.cloudweave.model.*;

import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@Service
class RetrievalEngine implements RetrievalEnginePort, SearchCheck {
    record Trace(
            String mode,
            int recalled,
            int candidates,
            int embeddings,
            int reranks,
            int rerankTokens,
            boolean hot,
            List<String> fallbacks,
            long elapsedMs,
            Map<EvidenceGate.Reason, Integer> rejected) {}

    record Page(String indexVersion, List<Source> items, Trace trace) {}



    private final Knowledge knowledge;
    private final DocumentHeat heat;
    private final LibraryBudget budget;
    private final RetrievalPlans plans;
    private final CandidateStore candidates;
    private final Reranker ranker;
    private final HotQueries cache;
    private final RetrievalMeter meter;
    private final Identities identities;

    RetrievalEngine(
            Knowledge knowledge,
            LibraryBudget budget,
            RetrievalPlans plans,
            CandidateStore candidates,
            Reranker ranker,
            HotQueries cache,
            Identities identities,
            RetrievalMeter meter,
            DocumentHeat heat) {
        this.heat = heat;
        this.meter = meter;
        this.knowledge = knowledge;
        this.budget = budget;
        this.plans = plans;
        this.candidates = candidates;
        this.ranker = ranker;
        this.cache = cache;
        this.identities = identities;
    }

    private record Scope(List<Index> indexes, ModelDirectoryPort.Target client) {}

    private Scope prepare(Actor a, List<String> bases, RetrievalProfile plan) {
        var indexes = knowledge.indexes(a, bases);
        if (plan.mode() == Mode.RERANK) ranker.check(a.project());
        if (plan.mode() == Mode.KEYWORD) return new Scope(indexes, null);
        var first = indexes.getFirst();
        for (var index : indexes)
            if (!index.model().equals(first.model())
                    || !Objects.equals(first.embeddingRef(), index.embeddingRef()))
                throw Fault.conflict("跨库向量检索要求相同的向量模型与版本");
        return new Scope(indexes, knowledge.model(a, first));
    }

    public void check(Actor actor, AgentSpec spec) { validate(actor, spec); }

    public void validate(Actor actor, AgentSpec spec) {
        var p = plans.resolve(actor, spec.retrievalRef(), spec.knowledgeBase(), spec.topK());
        prepare(actor, p.bases(spec.knowledgeBase(), spec.topK()), p);
    }

    @Override
    public List<Source> prepare(Actor actor, String base, String ref, String question, int topK,
            boolean fallback, Consumer<String> notify, UUID run, io.cloudweave.production.LaunchPolicy.Evidence limits) {
        return prepare(actor, base, ref, question, topK, fallback, notify, run, limits, false);
    }

    @Override
    public List<Source> prepare(Actor actor, String base, String ref, String question, int topK,
            boolean fallback, Consumer<String> notify, UUID run, io.cloudweave.production.LaunchPolicy.Evidence limits,
            boolean assessment) {
        var page = search(actor, base, ref, question, topK, fallback, notify, run, assessment);
        var plan = plans.resolve(actor, ref, base, topK);
        var gate = new EvidenceGate(plan.evidence(), question);
        List<Source> selected = new ArrayList<>();
        for (var item : EvidenceLayout.place(page.items(), plan, question)) {
            String excerpt = EvidenceLayout.forPrompt(item.excerpt(), question, limits);
            // Never cite evidence that was lost when constructing the prompt.
            if (gate.check(excerpt) == EvidenceGate.Reason.ACCEPT)
                selected.add(new Source(item.sourceId(), item.title(), item.locator(), item.indexVersion(),
                        excerpt, item.kb(), item.documentKey()));
        }
        return selected;
    }

    Page search(
            Actor actor,
            String base,
            String ref,
            String query,
            int topK,
            boolean keywordFallback,
            Consumer<String> onFallback,
            UUID runId) {
        return search(actor, base, ref, query, topK, keywordFallback, onFallback, runId, false);
    }

    private Page search(Actor actor, String base, String ref, String query, int topK,
                        boolean keywordFallback, Consumer<String> onFallback, UUID runId, boolean assessment) {
        long start = System.nanoTime();
        identities.fresh(actor);
        var p = plans.resolve(actor, ref, base, topK);
        var bases = p.bases(base, topK);
        var scope = prepare(actor, bases, p);
        if (assessment && scope.client() != null) {
            var target = scope.client();
            scope = new Scope(scope.indexes(),
                    new ModelDirectoryPort.Target(target.profile(), target.client().forAssessment()));
        }
        budget.search(actor.project(), bases, query);
        var version =
                scope.indexes().stream()
                        .filter(i -> i.kb().equals(base))
                        .findFirst()
                        .orElseThrow()
                        .revision();
        var key = HotQueries.Key.of(actor, scope.indexes(), base, ref, p, topK, query);
        try (var lookup = cache.begin(key)) {
            if (lookup.items() != null) {
                ensureCurrent(actor, key);
                for (var source : lookup.items())
                    if (!actor.canReadDocument(source.kb(), source.documentKey())) throw Fault.missing();
                heat.record(actor, lookup.items());
                lookup.success(lookup.items());
                return new Page("v" + version, lookup.items(),
                        new Trace(p.mode().name(), 0, 0, 0, 0, 0, true,
                                List.of(), elapsed(start), Map.of()));
            }
            var page = recall(actor, key, bases, scope, keywordFallback, onFallback, runId, version, start);
            if (page.trace().fallbacks().isEmpty()) lookup.success(page.items());
            return page;
        }
    }

    private Page recall(Actor actor, HotQueries.Key key, List<String> bases, Scope scope,
                        boolean keywordFallback, Consumer<String> onFallback, UUID runId,
                        long version, long start) {
        var p = key.plan();
        var query = key.query();
        var fallback = new ArrayList<String>();
        boolean lexical = p.mode() != Mode.VECTOR;
        String vector = null;
        if (scope.client() != null) {
            try {
                vector =
                        Arrays.toString(meter.embed(actor, runId, "SEARCH", scope.client(), query));
            } catch (Fault ex) {
                if (!keywordFallback || !"EMBEDDING_FAILED".equals(ex.code)) throw ex;
                lexical = true;
                fallback.add("KEYWORD_ONLY");
                onFallback.accept("KEYWORD_ONLY");
            }
        }
        identities.fresh(actor);
        var hits = candidates.recall(actor, bases, query, vector, p, lexical);
        // Filter before truncating the candidate pool. Both degraded paths use this same pool.
        var gated = new EvidenceGate(p.evidence(), query).filter(hits);
        var pool = Ranking.fuse(gated.hits(), p);
        var sorted = pool;
        int calls = 0, tokens = 0;
        if (p.mode() == Mode.RERANK && !pool.isEmpty()) {
            ensureCurrent(actor, key);
            calls++;
            try {
                var docs = pool.stream().map(s -> s.title() + "\n" + s.excerpt()).toList();
                var result =
                        meter.rank(
                                actor,
                                runId,
                                ranker.modelKey(),
                                query,
                                docs,
                                () -> ranker.rank(actor.project(), query, docs),
                                Reranker.Result::tokens);
                tokens = result.tokens();
                sorted = Ranking.reorder(pool, result, p.minRerank());
            } catch (Fault ex) {
                if (!p.rerankFallback() || !"RERANK_UNAVAILABLE".equals(ex.code)) throw ex;
                fallback.add("RRF_ONLY");
                onFallback.accept("RRF_ONLY");
            }
        }
        ensureCurrent(actor, key);
        var items = sorted.stream().limit(key.limit()).toList();
        heat.record(actor, items);
        return new Page(
                "v" + version,
                items,
                new Trace(
                        p.mode().name(),
                        hits.size(),
                        pool.size(),
                        scope.client() == null ? 0 : 1,
                        calls,
                        tokens,
                        false,
                        List.copyOf(fallback),
                        elapsed(start),
                        gated.rejected()));
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private void ensureCurrent(Actor a, HotQueries.Key key) {
        identities.fresh(a);
        if (key.profile() != null
                && !key.plan().equals(plans.resolve(a, key.profile(), key.base(), key.limit())))
            throw Fault.conflict("检索期间检索配置发生变化，请重试");
        if (!knowledge
                .indexes(a, key.indexes().stream().map(Index::kb).toList())
                .equals(key.indexes())) throw Fault.conflict("检索期间知识库发生变化，请重试");
    }
}
