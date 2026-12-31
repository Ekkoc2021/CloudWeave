package io.cloudweave.evaluation;

import java.util.List;
import java.util.Map;

/** Read-only evidence. Passing an analysis does not change release eligibility. */
record Assessment(
        boolean passed, Map<String, Double> metrics, List<String> findings, Object detail) {
    Assessment {
        metrics = Map.copyOf(metrics);
        findings = List.copyOf(findings);
        if (metrics.isEmpty() || metrics.values().stream().anyMatch(x -> !Double.isFinite(x)))
            throw new IllegalArgumentException("评测结果必须包含有效的数值指标");
    }
}
