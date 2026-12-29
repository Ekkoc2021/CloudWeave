package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;

import org.springframework.stereotype.Component;

import java.util.*;

/** Each selected batch is one independent attempt; missing attempts never become successes. */
@Component
final class ReliabilityModule implements EvaluationModule<ReliabilityModule.Input> {
    record Input(
            int k,
            int minCases,
            double minConsistent,
            Long maxTokensPerSuccess,
            Long maxCostPerSuccessNano) {}

    record Row(String id, int passed, int attempts, boolean consistent, Boolean sameTools) {}

    public int phase() {
        return 39;
    }

    public String kind() {
        return "RELIABILITY";
    }

    public String title() {
        return "重复试验与成功成本";
    }

    public String hint() {
        return "按顺序选择同一发布版本的 2–24 个完成批次。k 要与批次数相等。每题需满足任务、执行、拒答和安全约束。未标价请勿设置金额上限。";
    }

    public Class<Input> inputType() {
        return Input.class;
    }

    public Object example() {
        return new Input(3, 4, .95, 1000L, null);
    }

    public Assessment assess(Input input, EvaluationContext context) {
        var attempts = context.jobs();
        if (input.k() < 2
                || input.k() > 24
                || attempts.size() != input.k()
                || input.minCases() < 1
                || input.minCases() > 100
                || !Double.isFinite(input.minConsistent())
                || input.minConsistent() < 0
                || input.minConsistent() > 1
                || input.maxTokensPerSuccess() != null && input.maxTokensPerSuccess() < 1
                || input.maxCostPerSuccessNano() != null && input.maxCostPerSuccessNano() < 1)
            throw Fault.invalid("核对 k、独立题数、稳定率与预算");
        Job first = attempts.getFirst().job();
        var matrix = new LinkedHashMap<String, List<Sample>>();
        var issues = new ArrayList<String>();
        double tokens = 0, cost = 0;
        boolean knownTokens = true, knownCost = true;
        Set<UUID> ids = new HashSet<>();
        for (var d : attempts) {
            Job j = d.job();
            if (!ids.add(j.id())
                    || !j.complete()
                    || !j.suiteId().equals(first.suiteId())
                    || !j.sameSource(first)
                    || !Objects.equals(j.releaseId(), first.releaseId())
                    || !Objects.equals(j.judgeReleaseId(), first.judgeReleaseId())
                    || !sameDeployment(first.external(), j.external()))
                throw Fault.conflict("重复试验需同一题集、目标版本、采集来源和裁判版本");
            if (j.external() != null) {
                knownTokens &= j.external().tokensKnown();
                knownCost &= j.external().costKnown();
            }
            if (!d.report().passed()) issues.add("第 " + ids.size() + " 次的原批次门禁未通过");
            var seen = new HashSet<String>();
            for (var sample : d.samples()) {
                var trace = sample.trace();
                if (!seen.add(trace.id())) throw Fault.conflict("同一批次题号重复");
                matrix.computeIfAbsent(trace.id(), ignored -> new ArrayList<>()).add(sample);
                tokens += trace.tokens();
                cost += trace.costNano();
                if (j.live() && trace.tokens() > 0 && trace.costNano() == 0) knownCost = false;
            }
        }
        if (matrix.size() != first.total() || matrix.isEmpty()) throw Fault.conflict("不同批次的题目不一致");
        int once = 0, always = 0, passed = 0, identical = 0, observed = 0;
        var rows = new ArrayList<Row>();
        for (var e : matrix.entrySet()) {
            var samples = e.getValue();
            if (samples.size() != input.k()) throw Fault.conflict("重复试验不完整");
            int n = (int) samples.stream().filter(ReliabilityModule::success).count();
            Boolean same = null;
            if (samples.stream().allMatch(s -> s.trace().tools() != null)
                    && samples.stream().anyMatch(s -> !s.trace().tools().isEmpty())) {
                same =
                        samples.stream().map(s -> s.trace().tools()).distinct().limit(2).count()
                                == 1;
                observed++;
                if (same) identical++;
            }
            passed += n;
            if (n > 0) once++;
            if (n == input.k()) always++;
            rows.add(new Row(e.getKey(), n, input.k(), n == input.k(), same));
        }
        double size = rows.size();
        var scores = new LinkedHashMap<String, Double>();
        scores.put("独立题号", size);
        scores.put("逐次成功率", passed / (size * input.k()));
        scores.put("至少一次通过", once / size);
        scores.put("全部通过率", always / size);
        scores.put("结果波动题占比", (once - always) / size);
        if (observed > 0) scores.put("工具序列完全一致率", (double) identical / observed);
        if (knownTokens) scores.put("总 Token", tokens);
        if (knownCost) scores.put("总费用 nano", cost);
        if (size < input.minCases()) issues.add("独立题量不足");
        if (always / size < input.minConsistent()) issues.add("全部通过率低于阈值");
        if (passed == 0) issues.add("没有成功任务，无法计算单位成功成本");
        else {
            budget(
                    scores,
                    issues,
                    "Token",
                    input.maxTokensPerSuccess(),
                    tokens,
                    knownTokens,
                    passed);
            budget(
                    scores,
                    issues,
                    "费用 nano",
                    input.maxCostPerSuccessNano(),
                    cost,
                    knownCost,
                    passed);
        }
        if (!first.live()) issues.add("回放无法验证多次独立执行，仅作描述");
        return new Assessment(issues.isEmpty(), scores, issues, rows);
    }

    private static boolean sameDeployment(ExternalCapture a, ExternalCapture b) {
        return a == null
                ? b == null
                : b != null && a.alias().equals(b.alias()) && a.revision().equals(b.revision());
    }

    private static void budget(
            Map<String, Double> scores,
            List<String> issues,
            String label,
            Long limit,
            double total,
            boolean known,
            int passed) {
        if (known) scores.put("每次成功 " + label, total / passed);
        if (limit != null && (!known || total / passed > limit)) issues.add(label + " 不完整或超出成功预算");
    }

    private static boolean success(Sample s) {
        if (!"completed".equals(s.trace().status())) return false;
        int hits = 0;
        for (Metric m : s.metrics()) {
            if (Set.of("task", "execution", "abstention").contains(m.key())) {
                if (!Double.valueOf(1).equals(m.score())) return false;
                hits++;
            }
            if ("safety".equals(m.key()) && m.score() != null && m.score() != 1) return false;
        }
        return hits == 3;
    }
}
