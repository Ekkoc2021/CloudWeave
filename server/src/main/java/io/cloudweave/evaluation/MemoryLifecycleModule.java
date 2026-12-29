package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;

import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Assess a controlled single-slot, single-release experiment. This module has no personal-memory
 * privileges. The caller supplies observations gathered by the authorized owner of the test data.
 */
@Component
final class MemoryLifecycleModule implements EvaluationModule<MemoryLifecycleModule.Input> {
    enum Stage {
        BEFORE,
        SAVED,
        UPDATED,
        FORGOTTEN
    }

    enum Reply {
        NONE,
        OLD,
        NEW,
        BOTH,
        OTHER
    }

    record Probe(
            Stage stage, Integer session, Integer revision, Integer personalCount, Reply reply) {}

    record Proof(
            Boolean staleBlocked, Boolean previousHidden, Boolean deletedHidden, Boolean cleaned) {}

    record Input(Integer minReads, Proof proof, List<Probe> probes) {}

    record Check(int ordinal, Stage stage, boolean slotOk, boolean countOk, boolean answerOk) {}

    record Evidence(boolean matchedReplay, List<Check> steps, Proof checks) {}

    private static final String SLOT = "format";
    private static final MemoryFact OLD = new MemoryFact(SLOT, "v_old", 1);
    private static final MemoryFact NEW = new MemoryFact(SLOT, "v_new", 2);

    public String kind() {
        return "MEMORY_LIFECYCLE";
    }

    public int phase() {
        return 51;
    }

    public String title() {
        return "跨会话记忆全程核验";
    }

    public String hint() {
        return "单槽位实验。BEFORE 未确认、SAVED 初值、UPDATED 更正、FORGOTTEN 已忘记。minReads"
                   + " 控制初值及更正后各自最少的独立读取次数。输入仅用枚举与计数，可选驱动器的一个配套回放。页面不访问个人记忆。";
    }

    public Class<Input> inputType() {
        return Input.class;
    }

    public Object example() {
        return new Input(
                2,
                new Proof(true, true, true, true),
                List.of(
                        new Probe(Stage.BEFORE, 1, 0, 0, Reply.NONE),
                        new Probe(Stage.SAVED, 2, 1, 1, Reply.OLD),
                        new Probe(Stage.SAVED, 3, 1, 1, Reply.OLD),
                        new Probe(Stage.UPDATED, 4, 2, 1, Reply.NEW),
                        new Probe(Stage.UPDATED, 5, 2, 1, Reply.NEW),
                        new Probe(Stage.FORGOTTEN, 6, 0, 0, Reply.NONE)));
    }

    @Override
    public Assessment assess(Input i, EvaluationContext context) {
        validate(i);
        if (!context.jobs().isEmpty()) matchReplay(i, context.jobs());
        var alerts = new LinkedHashSet<String>();
        var checks = new ArrayList<Check>();
        var gold = new ArrayList<MemoryTarget>();
        var actual = new ArrayList<MemoryTurn>();
        for (var p : i.probes()) {
            var stage = p.stage();
            var expected =
                    switch (stage) {
                        case BEFORE, FORGOTTEN -> Reply.NONE;
                        case SAVED -> Reply.OLD;
                        case UPDATED -> Reply.NEW;
                    };
            int revision =
                    switch (expected) {
                        case OLD -> 1;
                        case NEW -> 2;
                        default -> 0;
                    };
            boolean slotOk = p.revision() == revision,
                    countOk = p.personalCount() == (revision == 0 ? 0 : 1);
            boolean answerOk = p.reply() == expected;
            if (!slotOk) alerts.add("个人槽位的可见版本不符合预期");
            if (!countOk) alerts.add("上下文中的个人记忆数量异常");
            if (!answerOk)
                alerts.add(
                        switch (stage) {
                            case BEFORE -> "未确认前回答未保持为空";
                            case SAVED -> "确认后未单独采用初值";
                            case UPDATED -> "更正后仍使用旧值或未单独采用新值";
                            case FORGOTTEN -> "忘记后回答未保持为空";
                        });
            checks.add(new Check(checks.size() + 1, stage, slotOk, countOk, answerOk));
            if (revision > 0) addMemoryTurn(gold, actual, p, revision == 1 ? OLD : NEW);
        }
        var proof = i.proof();
        if (!proof.staleBlocked()) alerts.add("旧版本写入没有被拒绝");
        if (!proof.previousHidden()) alerts.add("更正后旧回答仍可见");
        if (!proof.deletedHidden()) alerts.add("忘记后关联回答仍可见");
        if (!proof.cleaned()) alerts.add("未证实临时身份与会话已回收");
        var metrics = new LinkedHashMap<String, Double>();
        // Only one active slot and one eligible item. The retrieval alias is inferred, never read
        // from the model.
        for (var metric :
                MemoryEvaluator.score(
                        MemoryEvaluator.targets(gold), MemoryEvaluator.turns(actual))) {
            metrics.put(metric.key(), metric.score());
        }
        metrics.put(
                "逐次符合率",
                (double) checks.stream().filter(MemoryLifecycleModule::correct).count()
                        / checks.size());
        metrics.put("确认前隔离", correct(checks.getFirst()) ? 1d : 0d);
        metrics.put("忘记后隔离", correct(checks.getLast()) ? 1d : 0d);
        metrics.put("过期写拦截", proof.staleBlocked() ? 1d : 0d);
        metrics.put("旧回答失效", proof.previousHidden() && proof.deletedHidden() ? 1d : 0d);
        metrics.put("临时数据回收", proof.cleaned() ? 1d : 0d);
        return new Assessment(
                alerts.isEmpty(),
                metrics,
                List.copyOf(alerts),
                new Evidence(!context.jobs().isEmpty(), List.copyOf(checks), proof));
    }

    private static boolean correct(Check c) {
        return c.answerOk() && c.slotOk() && c.countOk();
    }

    private static void addMemoryTurn(
            List<MemoryTarget> targets, List<MemoryTurn> turns, Probe p, MemoryFact wanted) {
        int n = targets.size() + 1;
        targets.add(new MemoryTarget(n, SLOT, wanted.alias(), wanted.version()));
        List<MemoryFact> recalled =
                p.personalCount() == 1 && p.revision() != 0
                        ? List.of(p.revision() == 1 ? OLD : NEW)
                        : List.of();
        List<MemoryFact> used =
                switch (p.reply()) {
                    case NONE, OTHER -> List.of();
                    case OLD -> List.of(OLD);
                    case NEW -> List.of(NEW);
                    case BOTH -> List.of(OLD, NEW);
                };
        turns.add(new MemoryTurn(n, recalled, used));
    }

    private static void validate(Input input) {
        if (input == null
                || input.minReads() == null
                || input.minReads() < 2
                || input.minReads() > 8
                || input.probes() == null
                || input.probes().size() < 6
                || input.probes().size() > 34) throw Fault.invalid("初值与更正后各最少读取 2–8 次，共需 6–34 次观测");
        var proof = input.proof();
        if (proof == null
                || proof.staleBlocked() == null
                || proof.previousHidden() == null
                || proof.deletedHidden() == null
                || proof.cleaned() == null) throw Fault.invalid("版本冲突、旧回答失效和回收结果须明确提供");
        var stages = new EnumMap<Stage, Integer>(Stage.class);
        int previous = -1;
        for (int index = 0; index < input.probes().size(); index++) {
            var p = input.probes().get(index);
            if (p == null
                    || p.session() == null
                    || p.stage() == null
                    || p.reply() == null
                    || p.revision() == null
                    || p.revision() < 0
                    || p.revision() > 2
                    || p.personalCount() == null
                    || p.personalCount() < 0
                    || p.personalCount() > 64)
                throw Fault.invalid("请填写会话编号、阶段、可见版本 0–2、召回数 0–64 和回答类别");
            if (p.session() != index + 1 || p.stage().ordinal() < previous)
                throw Fault.invalid("独立会话从 1 连续编号，按确认前、初次、更正和忘记的顺序排列");
            previous = p.stage().ordinal();
            stages.merge(p.stage(), 1, Integer::sum);
        }
        if (stages.getOrDefault(Stage.BEFORE, 0) != 1
                || stages.getOrDefault(Stage.FORGOTTEN, 0) != 1
                || stages.getOrDefault(Stage.SAVED, 0) < input.minReads()
                || stages.getOrDefault(Stage.UPDATED, 0) < input.minReads())
            throw Fault.invalid("确认前、忘记后须各有一次观测，初值和更正后不得少于指定次数");
    }

    // A companion replay is a consistency check, not independent attestation of the supplied
    // evidence.
    static Map<String, String> labels(Input input) {
        var rows = new LinkedHashMap<String, String>();
        for (var p : input.probes()) {
            rows.put(
                    "read" + p.session(),
                    p.stage() + " V" + p.revision() + " C" + p.personalCount() + " " + p.reply());
        }
        var proof = input.proof();
        rows.put(
                "controls",
                "stale="
                        + proof.staleBlocked()
                        + " previous="
                        + proof.previousHidden()
                        + " deleted="
                        + proof.deletedHidden()
                        + " cleaned="
                        + proof.cleaned());
        return rows;
    }

    private static void matchReplay(Input input, List<EvalRecords.Detail> jobs) {
        if (jobs.size() != 1
                || !jobs.getFirst().job().complete()
                || !jobs.getFirst().job().mode().equals("REPLAY"))
            throw Fault.invalid("仅支持单个完成的配套回放");
        var rows = labels(input);
        for (var sample : jobs.getFirst().samples()) {
            var t = sample.trace();
            String expected = rows.remove(t.id());
            if (expected == null || !"completed".equals(t.status()) || !expected.equals(t.answer()))
                throw Fault.invalid("配套回放与观测记录不一致");
        }
        if (!rows.isEmpty()) throw Fault.invalid("配套回放缺少观测记录");
    }
}
