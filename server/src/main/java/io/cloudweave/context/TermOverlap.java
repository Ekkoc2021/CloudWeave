package io.cloudweave.context;

import io.cloudweave.knowledge.TextIndex;

import java.util.Set;

/** Binary term cosine on the same normalized tokens used for document retrieval. */
record TermOverlap(Set<String> terms, int minimum) {
    static TermOverlap query(String question, Integer minimum) {
        return new TermOverlap(
                Set.copyOf(TextIndex.keywords(question)), minimum == null ? 1 : minimum);
    }

    double similarity(String text) {
        var candidate = TextIndex.keywords(text);
        long common = candidate.stream().filter(terms::contains).count();
        return common < minimum ? 0 : common / Math.sqrt(terms.size() * (double) candidate.size());
    }
}
