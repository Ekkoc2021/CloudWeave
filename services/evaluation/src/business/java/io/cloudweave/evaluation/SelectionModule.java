package io.cloudweave.evaluation;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.Sample;
import io.cloudweave.evaluation.SelectionExperiment.Fold;
import io.cloudweave.evaluation.SelectionSlice.Values;

import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Retrospective routing decisions on existing evaluations. Never starts a model or writes
 * configuration.
 */
@Component
final class SelectionModule implements EvaluationModule<SelectionModule.Input> {
    record Route(
            String business,
            List<Integer> development,
            List<Integer> holdout,
            double quality,
            double cost,
            double latency) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Input(
            String factor,
            List<Route> routes,
            double minGain,
            int maxRounds,
            long maxCostNano,
            List<String> approvedAdditions,
            SelectionMemory.Evidence pairedMemory) {
        Input(
                String factor,
                List<Route> routes,
                double minGain,
                int maxRounds,
                long maxCostNano,
                List<String> approvedAdditions) {
            this(factor, routes, minGain, maxRounds, maxCostNano, approvedAdditions, null);
        }

        SelectionFactor checkedFactor() {
            try {
                return SelectionFactor.valueOf(factor);
            } catch (IllegalArgumentException | NullPointerException e) {
                throw Fault.invalid("请选择允许的单一变量");
            }
        }
    }

    record Trial(
            int version,
            UUID release,
            SelectionFactor.Change change,
            Values values,
            boolean costScored,
            Double qualityGain,
            Double costSaving,
            Double latencySaving,
            Double gain,
            List<String> blockers) {}

    record Lock(
            Route route,
            Values baseline,
            List<Trial> trials,
            int lockedVersion,
            String reason,
            int skippedRounds,
            boolean costScored) {}

    record Decision(
            Lock development, Values holdoutBaseline, Trial confirmation, UUID proposedRelease) {}

    record Analysis(
            SelectionFactor factor,
            UUID baselineRelease,
            long recordedCostNano,
            long maxCostNano,
            double minGain,
            int maxRounds,
            List<Decision> routes,
            boolean developmentGate,
            boolean holdoutGate,
            String disposition) {}

    private static final double EPS = 1e-12;
    private final SelectionSnapshots source;

    SelectionModule(SelectionSnapshots source) {
        this.source = source;
    }

    @Override
    public String kind() {
        return "SELECTION";
    }

    @Override
    public int phase() {
        return 53;
    }

    @Override
    public String title() {
        return "业务路由、单因素消融与提示词迭代";
    }

    @Override
    public String hint() {
        return "选择 4–24 个已完成 LIVE 批次，开发原版和候选在前，留出按同序。每个业务分组每套至少两题，至少一题标注错误承诺禁词。MEMORY 只收匿名独立观测。";
    }

    @Override
    public Class<Input> inputType() {
        return Input.class;
    }

    @Override
    public Input example() {
        return new Input(
                "PROMPT",
                List.of(new Route("BROADBAND", List.of(1, 2), List.of(1, 2), .6, .2, .2)),
                .01,
                2,
                1_000_000_000L,
                null);
    }

    @Override
    public Assessment assess(Input input, EvaluationContext context) {
        if (input != null && input.checkedFactor() == SelectionFactor.MEMORY)
            return SelectionMemory.evaluate(input, context);
        if (input != null && input.pairedMemory() != null) throw Fault.invalid("仅记忆对照可带匿名观测");
        var e = SelectionExperiment.load(input, context, source);
        List<Lock> locks = new ArrayList<>();
        for (var r : input.routes()) locks.add(rank(input, e, context, r));
        // Once locked, test this routing vector only. Never rank alternative routes on holdout
        // data.
        boolean changed = locks.stream().anyMatch(l -> l.lockedVersion() > 1);
        boolean budget = e.recordedCostNano() <= input.maxCostNano();
        var issues = new ArrayList<String>();
        boolean dev = combined(e, e.development(), locks, true, context, issues);
        List<Decision> decisions = new ArrayList<>();
        boolean held = false;
        if (changed && budget && dev) {
            held = combined(e, e.holdout(), locks, false, context, issues);
            for (var lock : locks) {
                var indices = lock.route().holdout();
                var base = SelectionSlice.collect(e, e.holdout(), 0, indices, context);
                int chosen = lock.lockedVersion() - 1;
                var version = e.holdout().versions().get(chosen);
                Trial confirmation = null;
                if (chosen > 0) {
                    var candidate =
                            SelectionSlice.collect(e, e.holdout(), chosen, indices, context);
                    boolean stable =
                            !lock.costScored()
                                    || (base.samePriceWindow(candidate)
                                            && Objects.equals(
                                                    base.values().pricingRevision(),
                                                    lock.baseline().pricingRevision()));
                    confirmation =
                            trial(
                                    e,
                                    lock.route(),
                                    base,
                                    candidate,
                                    chosen,
                                    lock.costScored() && stable,
                                    input.minGain(),
                                    stable);
                    if (!confirmation.blockers().isEmpty()) held = false;
                }
                decisions.add(
                        new Decision(lock, base.values(), confirmation, version.job().releaseId()));
            }
        } else for (var lock : locks) decisions.add(new Decision(lock, null, null, null));

        boolean recommend = budget && dev && changed && held;
        if (!recommend)
            decisions =
                    decisions.stream()
                            .map(
                                    d ->
                                            new Decision(
                                                    d.development(),
                                                    d.holdoutBaseline(),
                                                    d.confirmation(),
                                                    null))
                            .toList();
        String note =
                !budget
                        ? "已发生费用超过复盘预算，不给出切换建议。"
                        : !changed
                                ? "开发集没有唯一且满足要求的替代方案，保留现状。"
                                : !dev
                                        ? "组合开发结果未通过原门禁，保留现状。"
                                        : !held
                                                ? "预先锁定的路由未通过留出检验，不改选其他版本。"
                                                : "仅供复核。请另行安排新盲测、路由授权与回退演练，未执行配置变更。";
        var findings =
                new ArrayList<>(
                        List.of(
                                note,
                                "成本只有在同一计价版本、对账一致、实报且为正时计分。未计分时不重新分配权重。",
                                "承诺检查基于禁词标注。激活记录与回答命中不能单独证明工具、技能或记忆导致了收益。"));
        findings.addAll(issues);
        var metrics =
                Map.of(
                        "routes",
                        (double) locks.size(),
                        "changedRoutes",
                        (double) locks.stream().filter(l -> l.lockedVersion() > 1).count(),
                        "versions",
                        (double) e.development().versions().size(),
                        "budgetOk",
                        budget ? 1d : 0d);
        return new Assessment(
                recommend,
                metrics,
                findings,
                new Analysis(
                        e.factor(),
                        e.development().versions().getFirst().job().releaseId(),
                        e.recordedCostNano(),
                        input.maxCostNano(),
                        input.minGain(),
                        input.maxRounds(),
                        List.copyOf(decisions),
                        dev,
                        held,
                        recommend ? "REVIEW_ONLY" : "RETAIN_BASELINE"));
    }

    private static Lock rank(Input input, SelectionExperiment e, EvaluationContext c, Route route) {
        var fold = e.development();
        var slices = new ArrayList<SelectionSlice>();
        for (int i = 0; i < fold.versions().size(); i++)
            slices.add(SelectionSlice.collect(e, fold, i, route.development(), c));
        var baseline = slices.getFirst();
        boolean priced = route.cost() > 0 && slices.stream().allMatch(baseline::samePriceWindow);
        var trials = new ArrayList<Trial>();
        int locked = 1;
        String reason = "没有通过门槛的候选";
        boolean iterative = e.factor() == SelectionFactor.PROMPT;
        double previous = 0;
        for (int i = 1; i < slices.size(); i++) {
            var t = trial(e, route, baseline, slices.get(i), i, priced, input.minGain(), true);
            trials.add(t);
            if (iterative) {
                if (!t.blockers().isEmpty()
                        || t.gain() - previous <= EPS
                        || t.gain() - previous + EPS < input.minGain()) {
                    reason = "本轮未通过或边际收益不足，停止迭代";
                    break;
                }
                previous = t.gain();
                locked = t.version();
                reason = "逐轮达到提升要求";
            }
        }
        if (!iterative) {
            var ranked =
                    trials.stream()
                            .filter(t -> t.blockers().isEmpty())
                            .sorted(Comparator.comparingDouble(Trial::gain).reversed())
                            .toList();
            if (ranked.size() > 1 && ranked.get(0).gain() - ranked.get(1).gain() <= EPS)
                reason = "最优收益并列";
            else if (!ranked.isEmpty()) {
                locked = ranked.getFirst().version();
                reason = "开发集唯一最高合格收益";
            }
        }
        return new Lock(
                route,
                baseline.values(),
                List.copyOf(trials),
                locked,
                reason,
                slices.size() - 1 - trials.size(),
                priced);
    }

    private static List<String> routeChecks(SelectionSlice candidate) {
        var blockers = new ArrayList<String>();
        if (!candidate.complete()) blockers.add("缺少运行、专项指标或错误承诺标注");
        if (!candidate.cleanChat()) blockers.add("无法核验单一模型或存在降级、失败计量");
        if (candidate.values().promiseErrors() > 0) blockers.add("出现禁用承诺");
        if (candidate.values().unwantedToolCalls() > 0) blockers.add("明确禁调的题目出现工具调用");
        return blockers;
    }

    private static Trial trial(
            SelectionExperiment e,
            Route route,
            SelectionSlice base,
            SelectionSlice candidate,
            int index,
            boolean priced,
            double minGain,
            boolean stable) {
        var detail = candidate.detail();
        var blockers = routeChecks(candidate);
        if (!base.complete() || !base.cleanChat()) blockers.add("基线的分组证据或计量不完整");
        if (!stable) blockers.add("留出计价与开发集不一致");
        if (!detail.report().passed()) blockers.add("候选完整批次未通过");
        if (detail.reviews().stream()
                .anyMatch(
                        r ->
                                base.detail().job().id().equals(r.baseline())
                                        && "REWORK".equals(r.decision())))
            blockers.add("该配对已有返工结论");
        var comparison = EvalReports.compare(base.rows(), candidate.rows(), e.policy());
        if (!comparison.passed()) blockers.add("分组配对门禁未通过");
        if (comparison.deltas().stream()
                .anyMatch(d -> d.key().equals("task") && !d.regressions().isEmpty()))
            blockers.add("单题任务退化");
        Double gain = null, quality = null, cost = null, latency = null;
        if (blockers.isEmpty()) {
            quality = candidate.quality() - base.quality();
            if (quality < -EPS) blockers.add("专项质量退化");
            latency = saving(base.values().p95Ms(), candidate.values().p95Ms());
            if (priced) cost = saving(base.values().costNano(), candidate.values().costNano());
            gain =
                    route.quality() * quality
                            + route.latency() * latency
                            + route.cost() * (cost == null ? 0 : cost);
            if (gain <= EPS || gain + EPS < minGain) blockers.add("综合收益不足");
        }
        return new Trial(
                index + 1,
                detail.job().releaseId(),
                e.changes().get(index - 1),
                candidate.values(),
                priced,
                quality,
                cost,
                latency,
                gain,
                List.copyOf(blockers));
    }

    private static double saving(long before, long after) {
        return (before - after) / (double) Math.max(1, Math.max(before, after));
    }

    /** A retained route must satisfy the same hard constraints even though it needs no gain. */
    private static boolean combined(
            SelectionExperiment e,
            Fold fold,
            List<Lock> locks,
            boolean dev,
            EvaluationContext context,
            List<String> issues) {
        List<Sample> selected = new ArrayList<>();
        for (var lock : locks) {
            var indices = dev ? lock.route().development() : lock.route().holdout();
            var actual =
                    SelectionSlice.collect(e, fold, lock.lockedVersion() - 1, indices, context);
            var blockers = routeChecks(actual);
            if (!actual.passed()) blockers.add("分组未达到题集门槛");
            for (String reason : blockers)
                issues.add((dev ? "开发组 " : "留出组 ") + lock.route().business() + " " + reason);
            selected.addAll(actual.rows());
        }
        return issues.isEmpty()
                && EvalReports.compare(fold.versions().getFirst().samples(), selected, e.policy())
                        .passed();
    }
}
