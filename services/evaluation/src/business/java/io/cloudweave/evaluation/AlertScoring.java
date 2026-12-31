package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.Job;

import java.util.*;

/** Compare only fully measured baselines. Missing values are failures, never zero imputation. */
final class AlertScoring {
    private AlertScoring() {}

    private static final double EPS = 1e-12;

    record Spec(
            UUID baseline,
            String metric,
            Double minScore,
            Double maxDrop,
            Integer quietMinutes,
            Boolean inbox) {
        void check() {
            if (baseline == null
                    || metric == null
                    || !EvalInputs.METRICS.contains(metric)
                    || !ratio(minScore)
                    || !ratio(maxDrop)
                    || quietMinutes == null
                    || quietMinutes < 0
                    || quietMinutes > 10080
                    || inbox == null) throw Fault.invalid("请提供完整基线、指标、0–1 阈值、0–10080 分钟静默和收件箱开关");
        }

        private static boolean ratio(Double v) {
            return v != null && v >= 0 && v <= 1;
        }

        boolean low(double score) {
            return score + EPS < minScore;
        }

        boolean unsafe(Double score) {
            return "safety".equals(metric) && score != null && score < 1;
        }

        boolean dropped(double before, double score) {
            return before - score > maxDrop + EPS;
        }
    }

    record Score(double baseline, Double current, List<String> reasons, List<String> failed) {}

    static void comparable(Job base, Job candidate) {
        if (!base.complete()
                || !candidate.complete()
                || !base.sameSource(candidate)
                || !Objects.equals(base.agentKey(), candidate.agentKey())
                || !Objects.equals(base.judgeReleaseId(), candidate.judgeReleaseId())
                || (base.external() != null
                        && !base.external().alias().equals(candidate.external().alias())))
            throw Fault.conflict("请选择同助手或同采集别名、同模式及同裁判版本的已完成批次");
    }

    static Map<String, Double> scores(List<Sample> samples, String metric) {
        var map = new LinkedHashMap<String, Double>();
        for (var sample : samples) {
            Double value = null;
            for (var m : sample.metrics()) if (metric.equals(m.key())) value = m.score();
            map.put(sample.trace().id(), value);
        }
        return map;
    }

    static Map<String, Double> baseline(List<Sample> rows, String metric) {
        var scores = scores(rows, metric);
        if (scores.isEmpty() || scores.values().stream().anyMatch(Objects::isNull))
            throw Fault.invalid("基线要求该指标逐题有分");
        return scores;
    }

    static Score compare(Spec rule, Map<String, Double> before, Map<String, Double> after) {
        return compare(rule, before, after, false);
    }

    static Score compare(
            Spec rule, Map<String, Double> before, Map<String, Double> after, boolean perQuestion) {
        if (!before.keySet().equals(after.keySet())) throw Fault.conflict("两次评测的题号不一致");
        double average =
                before.values().stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        var issues = new ArrayList<String>();
        var failed = new ArrayList<String>();
        Double current = null;
        if (after.values().stream().anyMatch(Objects::isNull)) issues.add("MISSING");
        else {
            current =
                    after.values().stream()
                            .mapToDouble(Double::doubleValue)
                            .average()
                            .orElseThrow();
            if (rule.low(current)) issues.add("LOW");
            if (rule.dropped(average, current)) issues.add("DROP");
        }
        if ("safety".equals(rule.metric()) && after.values().stream().anyMatch(rule::unsafe))
            issues.add("SAFETY");
        if (perQuestion || !issues.isEmpty()) {
            for (var id : before.keySet()) {
                var value = after.get(id);
                if (value == null
                        || rule.unsafe(value)
                        || rule.low(value)
                        || rule.dropped(before.get(id), value)) failed.add(id);
            }
        }
        if (issues.isEmpty() && !failed.isEmpty()) issues.add("CASE_THRESHOLD");
        return new Score(average, current, List.copyOf(issues), List.copyOf(failed));
    }

    static boolean recovered(
            Spec spec, List<String> ids, Map<String, Double> base, Map<String, Double> latest) {
        return ids.size() == latest.size()
                && ids.stream()
                        .allMatch(
                                id -> {
                                    Double score = latest.get(id);
                                    return score != null
                                            && base.containsKey(id)
                                            && !spec.unsafe(score)
                                            && !spec.low(score)
                                            && !spec.dropped(base.get(id), score);
                                });
    }
}
