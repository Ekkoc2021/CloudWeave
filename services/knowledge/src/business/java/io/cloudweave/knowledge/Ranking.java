package io.cloudweave.knowledge;

import io.cloudweave.knowledge.KnowledgePort.Source;

import java.util.*;

/** RRF combines positions, never cosine and text scores directly. */
final class Ranking {
    private Ranking() {}

    record Hit(Source source, int lexical, int vector) {
        double score(double weight) {
            return (lexical > 0 ? 1d / (60 + lexical) : 0)
                    + (vector > 0 ? weight / (60 + vector) : 0);
        }
    }

    static List<Source> fuse(List<Hit> hits, RetrievalProfile p) {
        return hits.stream()
                .sorted(
                        Comparator.comparingDouble((Hit h) -> h.score(p.vectorWeight()))
                                .reversed()
                                // Reindexing changes the UUID. Break ties on stable document
                                // coordinates.
                                .thenComparing(h -> h.source().kb())
                                .thenComparing(h -> h.source().documentKey())
                                .thenComparingInt(h -> h.source().locator().length())
                                .thenComparing(h -> h.source().locator())
                                .thenComparing(h -> h.source().sourceId()))
                .limit(p.candidateK())
                .map(Hit::source)
                .toList();
    }

    static List<Source> reorder(List<Source> pool, Reranker.Result result, double threshold) {
        return result.scores().stream()
                .filter(s -> s.relevance() >= threshold)
                .map(s -> pool.get(s.index()))
                .toList();
    }
}
