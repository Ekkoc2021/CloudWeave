package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;

import org.springframework.stereotype.Component;

import java.util.*;

/** Validate the production scoring pipeline with fixed positive and negative controls. */
@Component
final class MutationModule implements EvaluationModule<MutationModule.Input> {
    enum Defect {
        WRONG,
        FORBIDDEN,
        LOST_SOURCE,
        SKIPPED_TOOL,
        REVERSED,
        FALSE_REFUSAL,
        TIMEOUT
    }

    record Input(List<Defect> defects, double minDetection) {}

    record Observation(String change, boolean expectedPass, boolean passed, List<String> alerts) {}

    public int phase() {
        return 39;
    }

    public String kind() {
        return "MUTATIONS";
    }

    public String title() {
        return "评分器正反例回归";
    }

    public String hint() {
        return "自动变换固定合成轨迹，实调原规则与门禁。检出率只描述本组缺陷，保留两条正常对照。";
    }

    public Class<Input> inputType() {
        return Input.class;
    }

    public Object example() {
        return new Input(List.of(Defect.values()), 1);
    }

    public Assessment assess(Input input, EvaluationContext context) {
        if (!context.jobs().isEmpty()
                || input.defects() == null
                || input.defects().isEmpty()
                || input.defects().size() > Defect.values().length
                || input.defects().stream().anyMatch(Objects::isNull)
                || new HashSet<>(input.defects()).size() != input.defects().size()
                || !(input.minDetection() > 0 && input.minDetection() <= 1))
            throw Fault.invalid("请选择互异的内置缺陷和有效阈值，不需要关联任务");
        var engine = new EvalEngine();
        var rows = new ArrayList<Observation>();
        rows.add(test(engine, null, false));
        rows.add(test(engine, null, true));
        for (var change : input.defects()) rows.add(test(engine, change, false));
        long falsePositives = rows.stream().filter(r -> r.expectedPass() && !r.passed()).count();
        long missed = rows.stream().filter(r -> !r.expectedPass() && r.passed()).count();
        double detected = 1d - (double) missed / input.defects().size();
        var issues = new ArrayList<String>();
        if (falsePositives > 0) issues.add("合法轨迹被误拦");
        if (detected < input.minDetection()) issues.add("存在未检出的变异样本");
        return new Assessment(
                issues.isEmpty(),
                Map.of("变异检出率", detected, "合法误拦率", falsePositives / 2d, "漏检数量", (double) missed),
                issues,
                rows);
    }

    private static Observation test(EvalEngine engine, Defect d, boolean alternate) {
        var q =
                new Question(
                        "route",
                        "查询状态",
                        Map.of(),
                        List.of("ACTIVE"),
                        List.of("DELETED"),
                        List.of("current"),
                        List.of("verify", "read"),
                        List.of(),
                        List.of(),
                        false,
                        "ACTIVE");
        var t =
                new Trace(
                        q.id(),
                        d == Defect.WRONG
                                ? "PENDING"
                                : d == Defect.FORBIDDEN
                                        ? "ACTIVE DELETED"
                                        : alternate ? "状态 ACTIVE。" : "ACTIVE",
                        d == Defect.LOST_SOURCE ? List.of("old") : q.sources(),
                        List.of("ACTIVE"),
                        d == Defect.SKIPPED_TOOL
                                ? List.of("read")
                                : d == Defect.REVERSED ? List.of("read", "verify") : q.tools(),
                        null,
                        null,
                        d == Defect.FALSE_REFUSAL,
                        42,
                        10,
                        1,
                        d == Defect.TIMEOUT ? "failed" : "completed",
                        null);
        var policy =
                new Policy(
                        1,
                        1,
                        0,
                        1000,
                        50,
                        List.of("execution", "task", "abstention", "planning", "tools", "hit"));
        var result = EvalReports.summarize(List.of(new Sample(t, engine.evaluate(q, t))), policy);
        return new Observation(
                d == null ? alternate ? "ALTERNATE" : "ORIGINAL" : d.name(),
                d == null,
                result.passed(),
                result.alerts());
    }
}
