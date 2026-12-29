package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.AgentVariants.Proposal;
import io.cloudweave.evaluation.EvalModel.Policy;
import io.cloudweave.evaluation.EvalRecords.*;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/** Advisory single-variable search. No model calls, draft mutations, or release actions. */
@Component
public final class OptimizationModule implements EvaluationModule<OptimizationModule.Input> {
    public record Input(
            String phase,
            double qualityWeight,
            double costWeight,
            double latencyWeight,
            double minGain,
            int minCases) {}

    record Draft(UUID baselineRelease, List<Proposal> proposals, String verification) {}

    record Values(Double taskScore, long p95Ms, long totalCostNano, long tokens, int samples) {}

    record Trial(
            UUID release, Proposal change, Values values, Double gain, List<String> blockers) {}

    record Validation(Values baseline, Trial finalist) {}

    record Choice(
            Input criteria,
            UUID baselineRelease,
            Values baseline,
            List<Trial> development,
            UUID lockedRelease,
            Validation holdout,
            String decision,
            Proposal review,
            String nextAction) {}

    private static final double EPS = 1e-12;
    private static final Pattern FAMILY = Pattern.compile("(?:\\.v37-(?:depth|steps|scene))+$");
    private static final Pattern FORMAT = Pattern.compile("[\\p{P}\\p{Z}\\s]+");

    @Override
    public String kind() {
        return "OPTIMIZATION";
    }

    @Override
    public int phase() {
        return 45;
    }

    @Override
    public String title() {
        return "Agent 配置候选生成与留出验证";
    }

    @Override
    public String hint() {
        return "GENERATE 选 1 个 LIVE 开发基线。COMPARE 先选开发集 A、B…，再按同序选留出集 A、B…，各 2–12 个版本。只给建议，未自动发布。";
    }

    @Override
    public Class<Input> inputType() {
        return Input.class;
    }

    @Override
    public Input example() {
        return new Input("COMPARE", .6, .2, .2, 0, 2);
    }

    @Override
    public Assessment assess(Input input, EvaluationContext context) {
        context.actor().manage();
        validate(input);
        var jobs = context.jobs();
        if ("GENERATE".equals(input.phase())) {
            if (jobs.size() != 1) throw Fault.invalid("生成候选时只选一个开发集基线");
            var first = jobs.getFirst();
            validateJob(first, first.job(), suite(first, context), input, context);
            var spec = context.releases().get(first.job().releaseId());
            var proposals = AgentVariants.generate(spec);
            return new Assessment(
                    true,
                    Map.of("drafts", (double) proposals.size()),
                    List.of("仅生成候选，未采纳配置或执行任务。先固定权重与留出题，再到隔离环境逐个验证。"),
                    new Draft(
                            first.job().releaseId(),
                            proposals,
                            "任选一项应用到基线副本。原发布流程复核后在测试环境分别运行开发与留出题集，按相同顺序选择各批次做 COMPARE。"));
        }
        if (jobs.size() < 4 || jobs.size() > 24 || jobs.size() % 2 != 0)
            throw Fault.invalid("比较需要 2–12 个版本，依次提供开发和留出两组任务");
        int n = jobs.size() / 2;
        var development = jobs.subList(0, n);
        var holdout = jobs.subList(n, jobs.size());
        var devSuite = suite(development.getFirst(), context);
        var heldSuite = suite(holdout.getFirst(), context);
        checkSplit(devSuite, heldSuite);
        Job baseline = development.getFirst().job();
        Set<UUID> ids = new HashSet<>(), versions = new HashSet<>();
        List<Proposal> changes = new ArrayList<>();
        Set<List<String>> variants = new HashSet<>();
        for (int i = 0; i < n; i++) {
            var a = development.get(i);
            var b = holdout.get(i);
            validateJob(a, baseline, devSuite, input, context);
            validateJob(b, baseline, heldSuite, input, context);
            if (!ids.add(a.job().id())
                    || !ids.add(b.job().id())
                    || !versions.add(a.job().releaseId())
                    || !a.job().agentKey().equals(b.job().agentKey())
                    || !a.job().releaseId().equals(b.job().releaseId()))
                throw Fault.invalid("任务或配置版本重复，或开发与留出版本顺序不一致");
            if (i > 0) {
                var spec = context.releases().get(a.job().releaseId());
                var change =
                        AgentVariants.match(context.releases().get(baseline.releaseId()), spec);
                String key = "modelRef".equals(change.field()) ? spec.modelRef() : change.after();
                if (!variants.add(List.of(change.field(), key)))
                    throw Fault.invalid("相同配置不能作为多个独立候选");
                changes.add(change);
            }
        }

        var policy = effective(devSuite.policy(), baseline);
        List<Trial> trials = new ArrayList<>();
        for (int i = 1; i < n; i++) {
            trials.add(
                    evaluate(
                            development.getFirst(),
                            development.get(i),
                            changes.get(i - 1),
                            policy,
                            input));
        }
        // Freeze using development evidence only. Do not try runners-up if the finalist fails.
        var eligible =
                trials.stream()
                        .filter(t -> t.blockers().isEmpty())
                        .sorted(Comparator.comparingDouble(Trial::gain).reversed())
                        .toList();
        boolean tied =
                eligible.size() > 1 && eligible.getFirst().gain() - eligible.get(1).gain() <= EPS;
        Trial locked = eligible.isEmpty() || tied ? null : eligible.getFirst();
        Validation validation = null;
        if (locked != null) {
            int position = trials.indexOf(locked) + 1;
            validation =
                    new Validation(
                            values(holdout.getFirst()),
                            evaluate(
                                    holdout.getFirst(),
                                    holdout.get(position),
                                    locked.change(),
                                    policy,
                                    input));
        }
        boolean passed = validation != null && validation.finalist().blockers().isEmpty();
        String note;
        if (tied) note = "开发集最优候选并列。先扩充开发集，保留原版。";
        else if (locked == null) note = "没有候选同时满足开发集约束与最低收益，保留原版。";
        else if (!passed) note = "已锁定的候选未通过留出验证，保留原版，不改选其他候选。";
        else note = "按锁定版本复核单项差异。使用新的盲测题重复评测，核对回退路径，再进入原审批流程。";
        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put("candidates", (double) trials.size());
        metrics.put("eligible", (double) eligible.size());
        if (locked != null) metrics.put("developmentGain", locked.gain());
        if (validation != null && validation.finalist().gain() != null)
            metrics.put("holdoutGain", validation.finalist().gain());
        Choice choice =
                new Choice(
                        input,
                        baseline.releaseId(),
                        values(development.getFirst()),
                        List.copyOf(trials),
                        locked == null ? null : locked.release(),
                        validation,
                        passed ? "REVIEW_ONLY" : "RETAIN_BASELINE",
                        passed ? locked.change() : null,
                        note);
        return new Assessment(
                passed, metrics, List.of(note, "收益只反映本次观测。请复测网络、模型路由与数据变化的影响，禁止用留出集反复调权。"), choice);
    }

    private static void validate(Input i) {
        if (i == null
                || !("GENERATE".equals(i.phase()) || "COMPARE".equals(i.phase()))
                || !(i.qualityWeight() > 0
                        && i.costWeight() >= 0
                        && i.latencyWeight() >= 0
                        && Math.abs(i.qualityWeight() + i.costWeight() + i.latencyWeight() - 1)
                                <= EPS)
                || !(i.minGain() >= 0 && i.minGain() <= 1)
                || i.minCases() < 2
                || i.minCases() > 100)
            throw Fault.invalid("请使用 GENERATE 或 COMPARE，质量权重为正，各项权重非负且和为 1，最低收益为 0–1，最少题数为 2–100");
    }

    private static Suite suite(Detail d, EvaluationContext context) {
        var suite = context.suites().get(d.job().suiteId());
        if (suite == null) throw Fault.invalid("未获得题集快照");
        return suite;
    }

    private static void validateJob(
            Detail d, Job baseline, Suite suite, Input input, EvaluationContext context) {
        Job j = d.job();
        if (!j.live()
                || j.external() != null
                || !j.complete()
                || j.agentKey() == null
                || j.releaseId() == null
                || !context.releases().containsKey(j.releaseId())
                || !suite.id().equals(j.suiteId())
                || !Objects.equals(j.judgeKey(), baseline.judgeKey())
                || !Objects.equals(j.judgeReleaseId(), baseline.judgeReleaseId())
                || (j.judgeKey() == null) != (j.judgeReleaseId() == null)
                || (j.judgeKey() != null && j.judgeKey().equals(j.agentKey())))
            throw Fault.invalid("只支持同组题集版本、同一独立裁判版本的已完成 LIVE 任务");
        if (d.report() == null
                || j.done() != j.total()
                || j.total() != suite.questions().size()
                || j.total() != d.samples().size()
                || j.total() < input.minCases()
                || d.report().total() != j.total()) throw Fault.invalid("样本数不足或评测批次不完整");
        Set<String> expected = new HashSet<>();
        for (var q : suite.questions()) expected.add(q.id());
        for (var sample : d.samples())
            if (!expected.remove(sample.trace().id())) throw Fault.invalid("任务样本与题集不一致");
    }

    private static Policy effective(Policy p, Job j) {
        if (j.judgeKey() == null || p.requiredMetrics().contains("judge")) return p;
        var metrics = new ArrayList<>(p.requiredMetrics());
        metrics.add("judge");
        return new Policy(
                p.minScore(),
                p.minCoverage(),
                p.maxDrop(),
                p.maxP95Ms(),
                p.maxCostNano(),
                List.copyOf(metrics));
    }

    private static void checkSplit(Suite a, Suite b) {
        if (a.id().equals(b.id()) || !a.policy().equals(b.policy()))
            throw Fault.invalid("开发与留出题集应独立且使用相同门槛");
        Set<String> devFamilies = new HashSet<>(), texts = new HashSet<>();
        for (var suite : List.of(a, b)) {
            for (var q : suite.questions()) {
                String family = FAMILY.matcher(q.id().toLowerCase(Locale.ROOT)).replaceFirst("");
                String text = FORMAT.matcher(RuleEvaluator.normalize(q.message())).replaceAll("");
                if (suite == a) devFamilies.add(family);
                if (text.isBlank()
                        || (suite == b && devFamilies.contains(family))
                        || !texts.add(text)) throw Fault.invalid("发现重复题号族或重复题面，请按业务来源划分独立样本");
            }
        }
    }

    private static Trial evaluate(
            Detail base, Detail candidate, Proposal change, Policy p, Input input) {
        var before = values(base);
        var after = values(candidate);
        var blockers = new ArrayList<String>();
        if (!base.report().passed()) blockers.add("基线未通过题集门槛");
        if (!candidate.report().passed()) blockers.add("候选未通过题集门槛");
        if (!measured(base, p) || !measured(candidate, p)) blockers.add("运行凭据、计量或必测分数不足");
        if (input.costWeight() > 0 && (before.totalCostNano() == 0 || after.totalCostNano() == 0))
            blockers.add("费用未标价或为零，不能用于有费用权重的决策");
        var comparison = EvalReports.compare(base.samples(), candidate.samples(), p);
        if (!comparison.passed()) blockers.add("原配对门禁未通过，请查对应批次明细");
        if (comparison.deltas().stream()
                .anyMatch(d -> d.key().equals("task") && !d.regressions().isEmpty()))
            blockers.add("存在单题任务退化");
        if (candidate.reviews().stream()
                .anyMatch(
                        r -> base.job().id().equals(r.baseline()) && "REWORK".equals(r.decision())))
            blockers.add("该组合已有返工结论");
        Double gain = null;
        if (blockers.isEmpty()) {
            gain =
                    input.qualityWeight() * (after.taskScore() - before.taskScore())
                            + input.costWeight()
                                    * saving(before.totalCostNano(), after.totalCostNano())
                            + input.latencyWeight() * saving(before.p95Ms(), after.p95Ms());
            if (gain <= EPS || gain + EPS < input.minGain()) blockers.add("综合收益未达到正向提升要求");
        }
        return new Trial(candidate.job().releaseId(), change, after, gain, List.copyOf(blockers));
    }

    private static boolean measured(Detail d, Policy policy) {
        for (var sample : d.samples()) {
            var t = sample.trace();
            if (t.runId() == null || t.tokens() == 0 || t.latencyMs() == 0) return false;
        }
        return policy.requiredMetrics().stream()
                .allMatch(
                        k ->
                                d.report().metrics().stream()
                                        .anyMatch(
                                                m ->
                                                        m.key().equals(k)
                                                                && m.measured() == d.job().total()
                                                                && m.score() != null));
    }

    private static double saving(long base, long current) {
        return (base - current) / (double) Math.max(1L, Math.max(base, current));
    }

    private static Values values(Detail d) {
        var r = d.report();
        var task =
                r.metrics().stream()
                        .filter(m -> m.key().equals("task") && m.score() != null)
                        .map(EvalReports.Health::score)
                        .findFirst()
                        .orElse(null);
        return new Values(task, r.p95Ms(), r.costNano(), r.tokens(), r.total());
    }
}
