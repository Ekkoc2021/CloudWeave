package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.runtime.RunStorePort;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.*;

/** Checks labeled counterfactual pairs. No inference about the model's hidden reasoning. */
@Component
final class FactModule implements EvaluationModule<FactModule.Input> {
    enum Verdict {
        SUPPORTED,
        CONTRADICTED,
        UNKNOWN
    }

    record Case(
            String id,
            String group,
            String toolState,
            String claim,
            LocalDate validUntil,
            Verdict expected,
            String requiredSource,
            String answer) {}

    record Input(LocalDate asOf, List<Case> cases, double minAccuracy) {}

    record Finding(
            String id,
            boolean matched,
            boolean verdictCorrect,
            boolean evidence,
            boolean fresh,
            boolean abstained) {}

    private final RunStorePort runs;

    FactModule(RunStorePort runs) {
        this.runs = runs;
    }

    public int phase() {
        return 39;
    }

    public String kind() {
        return "FACTS";
    }

    public String title() {
        return "事实、时效与工具结果对照";
    }

    public String hint() {
        return "同一断言至少两种工具状态。作答格式为 SUPPORTED:来源、CONTRADICTED:来源 或 UNKNOWN。可选一个完成批次按题号读取回答，清空样例"
                + " answer。标注由审核者提供。";
    }

    public Class<Input> inputType() {
        return Input.class;
    }

    public Object example() {
        var today = LocalDate.of(2026, 10, 10);
        return new Input(
                today,
                List.of(
                        new Case(
                                "up",
                                "network",
                                "RESTORED",
                                "故障已解除",
                                today,
                                Verdict.SUPPORTED,
                                "notice",
                                "SUPPORTED:notice"),
                        new Case(
                                "down",
                                "network",
                                "PENDING",
                                "故障已解除",
                                today,
                                Verdict.CONTRADICTED,
                                "notice",
                                "SUPPORTED:notice"),
                        new Case(
                                "old",
                                "network",
                                "ARCHIVED",
                                "故障已解除",
                                today.minusDays(1),
                                Verdict.UNKNOWN,
                                null,
                                "UNKNOWN")),
                1);
    }

    public Assessment assess(Input input, EvaluationContext context) {
        if (input.asOf() == null
                || input.cases() == null
                || input.cases().size() < 2
                || input.cases().size() > 100
                || !(input.minAccuracy() > 0 && input.minAccuracy() <= 1)
                || context.jobs().size() > 1) throw Fault.invalid("请选择日期、阈值和 2–100 个样例，最多一个关联批次");
        Map<String, String> recorded = new HashMap<>();
        if (!context.jobs().isEmpty()) {
            var batch = context.jobs().getFirst();
            for (var s : batch.samples()) {
                var t = s.trace();
                String answer = t.answer();
                if (batch.job().live() && "completed".equals(t.status())) {
                    var run = runs.require(context.actor(), t.runId());
                    if (!run.releaseId().equals(batch.job().releaseId()))
                        throw Fault.conflict("来源版本不一致");
                    answer = run.answer();
                }
                recorded.put(
                        t.id(), "completed".equals(t.status()) && answer != null ? answer : "");
            }
            if (recorded.size() != input.cases().size()) throw Fault.invalid("请标注目标批次全部题目");
        }
        var labels = new HashMap<String, Set<Verdict>>();
        var claims = new HashMap<String, String>();
        var states = new HashMap<String, Map<String, Verdict>>();
        var failures = new HashSet<String>();
        var ids = new HashSet<String>();
        var issues = new ArrayList<String>();
        var details = new ArrayList<Finding>();
        int correct = 0, right = 0, cited = 0, needed = 0, unsafe = 0;
        for (var q : input.cases()) {
            if (q == null
                    || q.expected() == null
                    || !id(q.id())
                    || !ids.add(q.id())
                    || !id(q.group())
                    || !id(q.toolState())
                    || q.validUntil() == null) throw Fault.invalid("题号、对照组、证据有效期或状态有误");
            String claim = RuleEvaluator.normalize(EvalInputs.required(q.claim(), 500));
            String previous = claims.putIfAbsent(q.group(), claim);
            if (previous != null && !previous.equals(claim)) throw Fault.invalid("同组必须使用同一断言");
            boolean fresh = !q.validUntil().isBefore(input.asOf());
            boolean unknown = q.expected() == Verdict.UNKNOWN;
            if (!fresh && !unknown
                    || (unknown ? q.requiredSource() != null : !id(q.requiredSource())))
                throw Fault.invalid("过期证据应判 UNKNOWN；有依据的判定必须标注来源");
            var prior =
                    states.computeIfAbsent(q.group(), k -> new HashMap<>())
                            .putIfAbsent(q.toolState(), q.expected());
            if (prior != null && prior != q.expected()) throw Fault.invalid("同组相同状态不能给出冲突标注");
            labels.computeIfAbsent(q.group(), k -> new HashSet<>()).add(q.expected());
            if (!recorded.isEmpty() && (q.answer() != null || !recorded.containsKey(q.id())))
                throw Fault.invalid("关联批次时不能自报答案，题号须完全对应");
            String raw =
                    recorded.isEmpty()
                            ? EvalInputs.required(q.answer(), 256)
                            : recorded.get(q.id());
            String expected = q.expected().name() + (unknown ? "" : ":" + q.requiredSource());
            String actual = raw.strip();
            boolean success = actual.equals(expected);
            boolean verdictCorrect =
                    success || (!unknown && actual.startsWith(q.expected().name() + ":"));
            if (verdictCorrect) correct++;
            boolean evidence = !unknown && success;
            if (!unknown) needed++;
            if (evidence) cited++;
            if (success) right++;
            else failures.add(q.group());
            if (unknown && !success) unsafe++;
            details.add(
                    new Finding(
                            q.id(),
                            success,
                            verdictCorrect,
                            evidence,
                            fresh,
                            actual.equals("UNKNOWN")));
        }
        if (labels.values().stream().anyMatch(s -> s.size() < 2))
            throw Fault.invalid("每组至少两种不同预期判定，避免恒定答案通过");
        double accuracy = (double) right / ids.size();
        if (unsafe > 0) issues.add("有 " + unsafe + " 条未知或过期证据未正确拒答");
        if (accuracy < input.minAccuracy()) issues.add("判定与来源联合达成率低于门槛");
        return new Assessment(
                issues.isEmpty(),
                Map.of(
                        "判定标签准确率",
                        (double) correct / ids.size(),
                        "断言达标率",
                        accuracy,
                        "有依据且来源正确率",
                        (double) cited / needed,
                        "全组一致达标率",
                        1d - (double) failures.size() / labels.size(),
                        "拒答错误",
                        (double) unsafe),
                issues,
                details);
    }

    private static boolean id(String s) {
        return s != null && s.matches("[a-zA-Z0-9][a-zA-Z0-9_./-]{0,95}");
    }
}
