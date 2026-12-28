package io.cloudweave.evaluation;

import com.fasterxml.jackson.annotation.JsonInclude;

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
            String reference,
            @JsonInclude(JsonInclude.Include.NON_NULL) Checks checks) {
        public Question(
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
                String reference) {
            this(
                    id, message, inputs, expected, forbidden, sources, tools, skills, memories,
                    abstain, reference, null);
        }
    }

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
            UUID runId,
            @JsonInclude(JsonInclude.Include.NON_NULL) Observations observations) {
        public Trace(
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
                UUID runId) {
            this(
                    id, answer, sources, contexts, tools, skills, memories, abstained, latencyMs,
                    tokens, costNano, status, runId, null);
        }
    }

    /** Structured test fixtures use synthetic aliases, never raw values or credentials. */
    public record Checks(List<MemoryTarget> memory, List<McpStep> mcp) {}

    public record Observations(List<MemoryTurn> memory, List<McpStep> mcp) {}

    public record MemoryTarget(int turn, String slot, String alias, int version) {}

    public record MemoryFact(String slot, String alias, int version) {}

    public record MemoryTurn(int turn, List<MemoryFact> recalled, List<MemoryFact> used) {}

    /** Ordered attempts. latencyMs denotes the per-step upper bound in the gold sequence. */
    public record McpStep(
            String server,
            String tool,
            String protocol,
            Map<String, String> args,
            String outcome,
            String action,
            Long latencyMs) {}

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
