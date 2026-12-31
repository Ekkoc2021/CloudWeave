package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalRecords.*;

import java.time.Instant;
import java.util.*;

/** Read-only diagnostics. A trend or a predicate result can never approve a review. */
public final class EvalTrends {
    private EvalTrends() {}

    public record Request(
            List<UUID> jobs,
            EvalDecisions.Graph graph,
            String metric,
            Double minScore,
            Double maxDrop) {
        public Request checked() {
            if (jobs == null
                    || jobs.isEmpty()
                    || jobs.size() > 12
                    || jobs.stream().anyMatch(Objects::isNull)
                    || new HashSet<>(jobs).size() != jobs.size())
                throw Fault.invalid("请选择 1–12 个不重复的已完成批次");
            if (metric == null
                    || !EvalInputs.METRICS.contains(metric)
                    || !EvalDecisions.ratio(minScore)
                    || minScore == 0
                    || !EvalDecisions.ratio(maxDrop))
                throw Fault.invalid("请选择已登记的趋势指标，最低分为 (0,1]，最大降幅为 [0,1]");
            return new Request(
                    List.copyOf(jobs), EvalDecisions.validate(graph), metric, minScore, maxDrop);
        }
    }

    public record Result(boolean advisoryOnly, String metric, List<Point> points) {}

    public record Point(
            UUID job,
            Instant finishedAt,
            Double score,
            int measured,
            int total,
            long p95Ms,
            Long costNano,
            boolean reportPassed,
            EvalDecisions.Outcome decision,
            Change previous,
            Change first,
            List<String> alerts) {}

    public record Change(
            int paired,
            Double before,
            Double after,
            Double delta,
            List<String> missing,
            List<String> regressions) {}

    /**
     * The caller loads the requested jobs through the project ACL. The analysis also validates
     * request identity and comparability, regardless of SQL/list ordering.
     */
    public static Result analyze(Request request, List<Detail> details) {
        if (request == null) throw Fault.invalid("缺少趋势分析请求");
        var rules = request.checked();
        var batches = ordered(rules.jobs(), details);
        var points = new ArrayList<Point>();
        Map<String, Double> first = null, previous = null;
        for (var batch : batches) {
            var scores = observations(batch, rules.metric());
            if (first != null && !first.keySet().equals(scores.keySet()))
                throw Fault.conflict("批次题号不一致，无法分析趋势");
            var warnings = new ArrayList<String>();
            var report = batch.report();
            if (!report.passed()) warnings.add("原评测门禁未通过，需检查批次报告");
            var decision = EvalDecisions.evaluateChecked(rules.graph(), report);
            if (!decision.state().equals("PASS"))
                warnings.add(decision.state().equals("MISSING") ? "复合指标缺测" : "复合指标未达标");

            var stats =
                    scores.values().stream()
                            .filter(Objects::nonNull)
                            .mapToDouble(Double::doubleValue)
                            .summaryStatistics();
            int measured = (int) stats.getCount();
            Double mean = measured == 0 ? null : stats.getAverage();
            if (measured != scores.size())
                warnings.add("趋势指标实测 " + measured + "/" + scores.size() + "，请核对适用范围与观测完整性");
            if (mean != null && mean + 1e-12 < rules.minScore())
                warnings.add("趋势指标低于最低分 " + rules.minScore());

            Change recent =
                    previous == null
                            ? null
                            : compare(previous, scores, rules.maxDrop(), "上批", warnings);
            Change original =
                    first == previous
                            ? recent
                            : compare(first, scores, rules.maxDrop(), "首批", warnings);
            points.add(
                    new Point(
                            batch.job().id(),
                            batch.job().finishedAt(),
                            mean,
                            measured,
                            scores.size(),
                            report.p95Ms(),
                            batch.job().external() != null && !batch.job().external().costKnown()
                                    ? null
                                    : report.costNano(),
                            report.passed(),
                            decision,
                            recent,
                            original,
                            List.copyOf(warnings)));
            if (first == null) first = scores;
            previous = scores;
        }
        return new Result(true, rules.metric(), List.copyOf(points));
    }

    private static List<Detail> ordered(List<UUID> jobs, List<Detail> details) {
        if (details == null || details.size() != jobs.size()) throw Fault.conflict("批次数据不完整");
        var remaining = new HashSet<>(jobs);
        var sorted = new ArrayList<Detail>();
        Job first = null;
        for (var detail : details) {
            if (detail == null
                    || detail.job() == null
                    || detail.report() == null
                    || detail.samples() == null) throw Fault.conflict("仅支持已生成完整报告的批次");
            var job = detail.job();
            if (!remaining.remove(job.id())
                    || job.suiteId() == null
                    || !job.complete()
                    || job.finishedAt() == null
                    || job.done() != job.total()
                    || job.total() < 1
                    || job.total() > 100
                    || job.total() != detail.samples().size()
                    || job.total() != detail.report().total())
                throw Fault.conflict("批次未完成、标识不一致或样本不完整");
            if (first == null) first = job;
            if ((!job.live() && !"REPLAY".equals(job.mode()))
                    || !first.suiteId().equals(job.suiteId())
                    || !first.sameSource(job)
                    || !Objects.equals(first.judgeKey(), job.judgeKey())
                    || !Objects.equals(first.judgeReleaseId(), job.judgeReleaseId())
                    || ((job.judgeKey() == null) != (job.judgeReleaseId() == null))
                    || (!job.live() && job.judgeKey() != null))
                throw Fault.conflict("趋势分析须使用同一题集版本、采集模式与裁判版本");
            sorted.add(detail);
        }
        sorted.sort(
                Comparator.comparing((Detail d) -> d.job().finishedAt())
                        .thenComparing(d -> d.job().id()));
        return sorted;
    }

    private static Map<String, Double> observations(Detail detail, String key) {
        var scores = new TreeMap<String, Double>();
        for (var sample : detail.samples()) {
            if (sample == null || sample.trace() == null || sample.metrics() == null)
                throw Fault.conflict("批次缺少评测记录");
            var id = sample.trace().id();
            if (id == null || id.isBlank() || scores.containsKey(id))
                throw Fault.conflict("批次题号无效或重复");
            Double value = null;
            boolean observed = false;
            for (var m : sample.metrics()) {
                if (!key.equals(m.key())) continue;
                if (observed || (m.score() != null && !EvalDecisions.ratio(m.score())))
                    throw Fault.conflict("趋势指标重复或超出范围");
                value = m.score();
                observed = true;
            }
            scores.put(id, value);
        }
        return scores;
    }

    private static Change compare(
            Map<String, Double> before,
            Map<String, Double> after,
            double limit,
            String label,
            List<String> warnings) {
        var base = new DoubleSummaryStatistics();
        var target = new DoubleSummaryStatistics();
        var missing = new ArrayList<String>();
        var regressions = new ArrayList<String>();
        for (var id : before.keySet()) {
            var a = before.get(id);
            var b = after.get(id);
            if (a == null || b == null) {
                if (a != null) missing.add(id);
                continue;
            }
            base.accept(a);
            target.accept(b);
            if (b + 1e-12 < a) regressions.add(id);
        }
        if (!missing.isEmpty())
            warnings.add("较" + label + "有 " + missing.size() + " 题不再可测，请检查不适用原因");
        if (base.getCount() == 0) {
            warnings.add("与" + label + "无可配对题，无法判断变化");
            return new Change(0, null, null, null, List.copyOf(missing), List.of());
        }
        double diff = target.getAverage() - base.getAverage();
        if (diff < -limit - 1e-12) warnings.add("较" + label + "配对均分下降超过 " + limit);
        return new Change(
                (int) base.getCount(),
                base.getAverage(),
                target.getAverage(),
                diff,
                List.copyOf(missing),
                List.copyOf(regressions));
    }
}
