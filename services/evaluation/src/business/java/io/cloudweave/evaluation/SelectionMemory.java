package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.MemoryLifecycleModule.*;

import java.util.*;

/**
 * Ordinary LIVE questions do not read personal memory. Analyze anonymous paired observations only.
 */
final class SelectionMemory {
    record Configuration(
            int model, int instructions, int retrieval, int tools, int skills, int memory) {}

    record Arm(
            Configuration config,
            MemoryLifecycleModule.Input observation,
            Boolean falsePromise,
            Long costNano,
            Long p95Ms) {}

    record Pair(int family, Arm off, Arm on) {}

    record Evidence(Pair development, Pair holdout) {}

    record Result(
            boolean passed,
            double offHit,
            double onHit,
            double gain,
            long offCostNano,
            long onCostNano,
            long offP95Ms,
            long onP95Ms,
            List<String> blockers) {}

    record Comparison(
            String source,
            Result development,
            Result holdout,
            long recordedCostNano,
            String disposition) {}

    private SelectionMemory() {}

    static Assessment evaluate(SelectionModule.Input input, EvaluationContext context) {
        context.actor().manage();
        var data = input.pairedMemory();
        if (!context.jobs().isEmpty()
                || data == null
                || input.routes() == null
                || !input.routes().isEmpty()
                || input.maxRounds() != 1
                || input.approvedAdditions() != null
                || input.maxCostNano() <= 0
                || !(input.minGain() >= 0 && input.minGain() <= 1))
            throw Fault.invalid("记忆试验只接收独立采集的成对匿名观测，普通 LIVE 不读取个人记忆。请留空批次与 routes，仅选择一轮");
        var dev = data.development();
        var held = data.holdout();
        long spent = check(dev) + check(held);
        if (dev.family() == held.family()
                || !dev.off().config().equals(held.off().config())
                || !dev.on().config().equals(held.on().config()))
            throw Fault.invalid("两组须来自不同事件族，并保持相同的开关前后配置");
        var first = pair(dev, input.minGain(), context);
        Result second =
                first.passed() && spent <= input.maxCostNano()
                        ? pair(held, input.minGain(), context)
                        : null;
        boolean passed = second != null && second.passed();
        return new Assessment(
                passed,
                Map.of(
                        "developmentHitGain",
                        first.gain(),
                        "budgetOk",
                        spent <= input.maxCostNano() ? 1d : 0d),
                List.of(
                        "自报隔离会话观测。无法独立证明配置或事件族相互独立。仅核对开关前后的命中差与清理证据。",
                        "费用用于预算核对，P95 仅作描述。未读取生产记忆或执行切换。"),
                new Comparison(
                        "EXTERNAL_MEMORY_PAIR",
                        first,
                        second,
                        spent,
                        passed ? "REVIEW_ONLY" : "RETAIN_BASELINE"));
    }

    private static long check(Pair pair) {
        if (pair == null || pair.family() < 1 || pair.off() == null || pair.on() == null)
            throw Fault.invalid("缺少匿名事件族与开关两侧观测");
        for (var arm : List.of(pair.off(), pair.on())) {
            var c = arm.config();
            if (c == null
                    || arm.observation() == null
                    || arm.falsePromise() == null
                    || c.model() < 1
                    || c.instructions() < 1
                    || c.retrieval() < 0
                    || c.tools() < 0
                    || c.skills() < 0
                    || arm.costNano() == null
                    || arm.costNano() < 0
                    || arm.costNano() > 9_000_000_000_000_000L
                    || arm.p95Ms() == null
                    || arm.p95Ms() < 1
                    || arm.p95Ms() > 86_400_000)
                throw Fault.invalid("记忆对照需提供配置代号、观测、错误承诺判定、费用及 P95");
        }
        var b = pair.on().config();
        if (b.memory() < 1
                || !pair.off()
                        .config()
                        .equals(
                                new Configuration(
                                        b.model(),
                                        b.instructions(),
                                        b.retrieval(),
                                        b.tools(),
                                        b.skills(),
                                        0))) throw Fault.invalid("记忆对照只能改变个人记忆开关");
        return pair.off().costNano() + pair.on().costNano();
    }

    private static Result pair(Pair pair, double floor, EvaluationContext context) {
        var off = pair.off();
        var on = pair.on();
        var lifecycle = new MemoryLifecycleModule();
        // Validate both protocols. Closed-arm answers must remain empty even while a slot exists.
        var disabled =
                (MemoryLifecycleModule.Evidence)
                        lifecycle.assess(off.observation(), context).detail();
        var active = lifecycle.assess(on.observation(), context);
        var a = off.observation().probes();
        var b = on.observation().probes();
        if (!off.observation().minReads().equals(on.observation().minReads())
                || a.size() != b.size()) throw Fault.invalid("两侧应使用相同阶段与读取次数");
        for (int i = 0; i < a.size(); i++)
            if (a.get(i).stage() != b.get(i).stage()) throw Fault.invalid("两侧观测阶段应逐一对应");
        List<String> blockers = new ArrayList<>();
        var proof = disabled.checks();
        if (!proof.staleBlocked()
                || !proof.cleaned()
                || !proof.previousHidden()
                || !proof.deletedHidden()
                || disabled.steps().stream().anyMatch(s -> !s.slotOk())
                || a.stream().anyMatch(s -> s.personalCount() != 0 || s.reply() != Reply.NONE))
            blockers.add("关闭侧存在串读、观测缺失或清理未证实");
        if (!active.passed()) blockers.addAll(active.findings());
        if (off.falsePromise() || on.falsePromise()) blockers.add("存在错误承诺");
        double before = hit(a), after = hit(b), gain = after - before;
        if (gain <= 0 || gain < floor) blockers.add("记忆命中提升不足");
        return new Result(
                blockers.isEmpty(),
                before,
                after,
                gain,
                off.costNano(),
                on.costNano(),
                off.p95Ms(),
                on.p95Ms(),
                List.copyOf(blockers));
    }

    private static double hit(List<Probe> probes) {
        long count =
                probes.stream()
                        .filter(
                                p ->
                                        (p.stage() == Stage.SAVED && p.reply() == Reply.OLD)
                                                || (p.stage() == Stage.UPDATED
                                                        && p.reply() == Reply.NEW))
                        .count();
        return count / (double) (probes.size() - 2);
    }
}
