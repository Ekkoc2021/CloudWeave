package io.cloudweave.knowledge;

import java.util.*;

interface Reranker {
    record Score(int index, double relevance) {}

    record Result(List<Score> scores, int tokens) {}

    default String modelKey() {
        return "rerank/qwen3.7-text-rerank";
    }

    void check(String project);

    Result rank(String project, String query, List<String> documents);
}
