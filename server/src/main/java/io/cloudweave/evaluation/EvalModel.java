package io.cloudweave.evaluation;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class EvalModel {
    private EvalModel() {}

    public record Question(
            String id,
            String message,
            Map<String, String> inputs,
            List<String> expected,
            List<String> forbidden,
            List<String> sources,
            List<String> tools,
            List<String> skills,
            List<String> memories,
            boolean abstain,
            String reference) {}

    public record Trace(
            String id,
            String answer,
            List<String> sources,
            List<String> contexts,
            List<String> tools,
            List<String> skills,
            List<String> memories,
            boolean abstained,
            long latencyMs,
            long tokens,
            long costNano,
            String status,
            UUID runId) {}

    public record Metric(String key, Double score, String reason) {}

    public record Sample(Trace trace, List<Metric> metrics) {}

    public record Policy(
            double minScore,
            double minCoverage,
            double maxDrop,
            long maxP95Ms,
            long maxCostNano,
            List<String> requiredMetrics) {}
}
