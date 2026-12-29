package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.EvalModel.*;

import io.cloudweave.common.Fault;

import java.util.*;

/** Deterministic aggregation. Never replaces an unobserved dimension with a passing score. */
public final class EvalReports {
    private EvalReports() {}

    public record Report(
            int total,
            int completed,
            int failed,
            long tokens,
            long costNano,
            long p50Ms,
            long p95Ms,
            long p99Ms,
            boolean passed,
            List<String> alerts,
            List<Health> metrics,
            List<Task> tasks) {}

    public record Health(
            String key,
            int measured,
            double coverage,
            Double score,
            boolean required,
            String status) {}

    public record Task(
            String id,
            String priority,
            String key,
            String layer,
            String problem,
            List<String> cases,
            double gap,
            String suggestion,
            String verify,
            String source) {}

    public record Comparison(
            boolean passed,
            List<String> alerts,
            List<Delta> deltas,
            int improved,
            int regressed,
            int unchanged) {}

    public record Delta(
            String key,
            int paired,
            Double before,
            Double after,
            Double change,
            List<String> regressions,
            List<String> notApplicable) {}

    // Treat floating-point residue at the threshold as equality. Hard checks stay exact.
    private static final double EPS = 1e-12;
    private static final Set<String> MANDATORY = Set.of("execution", "abstention", "task");

    public static Report summarize(List<Sample> samples, Policy policy) {
        return summarize(Batch.index(samples, policy), policy);
    }

    private static Report summarize(Batch batch, Policy policy) {
        int total = batch.rows.size();
        var alerts = new ArrayList<String>();
        var health = new ArrayList<Health>();
        if (batch.failed > 0) alerts.add("执行失败 " + batch.failed + "/" + total + "，保留失败题并核对运行终态");
        long p95 = percentile(batch.latencies, 95);
        if (p95 > policy.maxP95Ms())
            alerts.add("P95 " + p95 + " ms 超过上限 " + policy.maxP95Ms() + " ms");
        if (batch.costNano > policy.maxCostNano())
            alerts.add("整批费用 " + batch.costNano + " nano 超过上限 " + policy.maxCostNano() + " nano");

        for (String key : batch.keys) {
            var stats = new DoubleSummaryStatistics();
            for (var row : batch.rows.values()) {
                Double score = row.get(key);
                if (score != null) stats.accept(score);
            }
            int measured = (int) stats.getCount();
            double coverage = (double) measured / total;
            Double mean = measured > 0 ? stats.getAverage() : null;
            boolean required = policy.requiredMetrics().contains(key);
            boolean mandatory = MANDATORY.contains(key);
            boolean hard = hardCheck(key);
            boolean missing =
                    measured == 0
                            || (required && coverage + EPS < policy.minCoverage())
                            || ((mandatory || policy.fullyMeasured(key)) && measured != total);
            boolean low =
                    mean != null
                            && (hard ? stats.getMin() < 1 : mean + EPS < policy.threshold(key));
            if (required && missing) alerts.add(key + " 覆盖不足，实测 " + measured + "/" + total);
            if (low && hard) alerts.add(key + " 存在未通过的强制检查");
            else if (low && required) alerts.add(key + " 均分低于 " + policy.threshold(key));
            health.add(
                    new Health(
                            key,
                            measured,
                            coverage,
                            mean,
                            required,
                            missing ? "MISSING" : low ? "LOW" : "PASS"));
        }
        return new Report(
                total,
                total - batch.failed,
                batch.failed,
                batch.tokens,
                batch.costNano,
                percentile(batch.latencies, 50),
                p95,
                percentile(batch.latencies, 99),
                alerts.isEmpty(),
                List.copyOf(alerts),
                List.copyOf(health),
                EvalDiagnosis.tasks(batch.rows, health, policy));
    }

    static boolean hardCheck(String key) {
        return key.equals("execution") || key.equals("abstention") || key.equals("safety");
    }

    // Latencies include failed attempts. For nearest rank the first observation has rank 1.
    private static long percentile(long[] sorted, int percent) {
        return sorted[(int) Math.ceil(sorted.length * (percent / 100.0)) - 1];
    }

    /** Compare the candidate against the baseline by case identity, never by list position. */
    public static Comparison compare(List<Sample> baseline, List<Sample> candidate, Policy policy) {
        var a = Batch.index(baseline, policy);
        var b = Batch.index(candidate, policy);
        if (!a.rows.keySet().equals(b.rows.keySet())) throw Fault.conflict("评测题号集合不一致，不能比较");
        var alerts = new ArrayList<>(summarize(b, policy).alerts());
        var refusals = new HashSet<String>();
        for (var sample : candidate) {
            if (sample.trace().abstained()) refusals.add(sample.trace().id());
        }
        var keys = new TreeSet<>(a.keys);
        keys.addAll(b.keys);
        var deltas = new ArrayList<Delta>();
        int improved = 0, regressed = 0, unchanged = 0;
        for (String key : keys) {
            var before = new DoubleSummaryStatistics();
            var after = new DoubleSummaryStatistics();
            var regressions = new ArrayList<String>();
            int lost = 0;
            var notApplicable = new ArrayList<String>();
            for (var id : a.rows.keySet()) {
                Double x = a.rows.get(id).get(key), y = b.rows.get(id).get(key);
                if (x == null) continue;
                if (y == null) {
                    if (!policy.requiredMetrics().contains(key)
                            && noLongerApplicable(key, b.rows.get(id), refusals.contains(id)))
                        notApplicable.add(id);
                    else lost++;
                    continue;
                }
                before.accept(x);
                after.accept(y);
                if (y + EPS < x) regressions.add(id);
            }
            if (lost > 0) alerts.add(key + " 有 " + lost + " 道原可测题在候选批次缺测");
            int count = (int) before.getCount();
            if (count == 0) {
                deltas.add(
                        new Delta(key, 0, null, null, null, List.of(), List.copyOf(notApplicable)));
                continue;
            }
            double change = after.getAverage() - before.getAverage();
            if (change < -policy.maxDrop() - EPS)
                alerts.add(key + " 配对均分下降超过 " + policy.maxDrop() + "，配对 " + count + " 题");
            if (change > EPS) improved++;
            else if (change < -EPS) regressed++;
            else unchanged++;
            deltas.add(
                    new Delta(
                            key,
                            count,
                            before.getAverage(),
                            after.getAverage(),
                            change,
                            List.copyOf(regressions),
                            List.copyOf(notApplicable)));
        }
        return new Comparison(
                alerts.isEmpty(),
                List.copyOf(alerts),
                List.copyOf(deltas),
                improved,
                regressed,
                unchanged);
    }

    /**
     * Null after a correction can mean the optional metric has no denominator anymore. Require
     * positive evidence from the scorer. Removing a metric or losing an observation must still
     * block the comparison. Do not inspect answer text or retained passages.
     */
    private static boolean noLongerApplicable(
            String key, Map<String, Double> scores, boolean abstained) {
        if (!scores.containsKey(key)
                || !Double.valueOf(1).equals(scores.get("task"))
                || !Double.valueOf(1).equals(scores.get("abstention"))) return false;
        if (abstained && scores.containsKey("expected") && scores.get("expected") == null) {
            return key.equals("faithfulness")
                    || key.equals("hallucinationFree")
                    || key.equals("noiseResistance");
        }
        // All returned sources are relevant and the evidence itself can still be checked.
        return key.equals("noiseResistance")
                && Double.valueOf(1).equals(scores.get("contextRelevance"))
                && scores.get("faithfulness") != null;
    }

    /**
     * One row per case, columns indexed by evaluator key. Presence in keys alone does not imply
     * coverage.
     */
    private record Batch(
            Map<String, Map<String, Double>> rows,
            Set<String> keys,
            int failed,
            long[] latencies,
            long tokens,
            long costNano) {
        static Batch index(List<Sample> samples, Policy policy) {
            if (samples == null || samples.isEmpty()) throw Fault.invalid("评测批次缺少样本");
            if (policy == null
                    || !unit(policy.minScore())
                    || !unit(policy.minCoverage())
                    || !unit(policy.maxDrop())
                    || policy.maxP95Ms() <= 0
                    || policy.maxCostNano() <= 0
                    || policy.requiredMetrics() == null
                    || !policy.requiredMetrics().containsAll(MANDATORY)
                    || policy.requiredMetrics().stream().anyMatch(k -> k == null || k.isBlank()))
                throw Fault.invalid("评测门槛或必测指标无效");

            var rows = new TreeMap<String, Map<String, Double>>();
            var keys = new TreeSet<>(policy.requiredMetrics());
            var latencies = new long[samples.size()];
            int failed = 0;
            long tokens = 0, cost = 0;
            for (var sample : samples) {
                if (sample == null || sample.trace() == null || sample.metrics() == null)
                    throw Fault.invalid("评测样本必须包含轨迹和指标");
                Trace trace = sample.trace();
                if (trace.id() == null || trace.id().isBlank() || rows.containsKey(trace.id()))
                    throw Fault.invalid("评测题号不能为空或重复");
                if (trace.latencyMs() < 0 || trace.tokens() < 0 || trace.costNano() < 0)
                    throw Fault.invalid("评测时延、用量和费用不能为负");
                if (trace.tokens() > Long.MAX_VALUE - tokens
                        || trace.costNano() > Long.MAX_VALUE - cost)
                    throw Fault.invalid("评测用量或费用累计溢出");
                tokens += trace.tokens();
                cost += trace.costNano();
                latencies[rows.size()] = trace.latencyMs();
                if (!"completed".equals(trace.status())) failed++;

                var scores = new HashMap<String, Double>();
                for (Metric metric : sample.metrics()) {
                    if (metric == null
                            || metric.key() == null
                            || metric.key().isBlank()
                            || scores.containsKey(metric.key())) throw Fault.invalid("评测指标不能为空或重复");
                    if (metric.score() != null && !unit(metric.score()))
                        throw Fault.invalid("评测指标必须在 0 到 1 之间");
                    scores.put(metric.key(), metric.score());
                }
                rows.put(trace.id(), scores);
                keys.addAll(scores.keySet());
            }
            Arrays.sort(latencies);
            return new Batch(rows, keys, failed, latencies, tokens, cost);
        }

        private static boolean unit(double value) {
            return value >= 0 && value <= 1;
        }
    }
}
