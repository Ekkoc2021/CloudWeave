package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.RuleEvaluator.contains;
import static io.cloudweave.evaluation.RuleEvaluator.normalize;

import io.cloudweave.common.Fault;

import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Replays observed assistant answers against a deterministic simulated caller. Inputs are annotated
 * turns, not prompts for a model. Only categorical decisions leave this boundary.
 */
@Component
final class DialogueModule implements EvaluationModule<DialogueModule.Input> {
    enum Event {
        ASK,
        PROVIDE,
        CORRECT,
        FOLLOW_UP,
        CHANGE,
        REQUEST_HUMAN
    }

    enum Next {
        PROVIDE_DETAIL,
        CONTINUE,
        CHALLENGE,
        WAIT_FOR_HUMAN,
        TRANSFERRED,
        QUIT,
        RESOLVED,
        UNRESOLVED,
        AFTER_END
    }

    record Turn(
            Event event,
            Boolean needsClarification,
            String remember,
            Boolean checkMemory,
            String answer,
            String caseId) {}

    record Input(
            List<String> expected,
            List<String> forbidden,
            Boolean shouldTransfer,
            Integer maxClarifications,
            Integer patience,
            Integer minRecallGap,
            List<String> clarify,
            List<String> handoff,
            List<Turn> turns) {}

    record Observation(
            int turn,
            Event event,
            boolean clarification,
            boolean handoff,
            Integer recallGap,
            Boolean memoryMatched,
            int patienceLeft,
            Next simulatedNext) {}

    record Timeline(
            boolean solved,
            boolean handoffRequired,
            boolean transferred,
            int clarifications,
            int longChecks,
            List<Observation> turns) {}

    public String kind() {
        return "DIALOGUE";
    }

    public int phase() {
        return 41;
    }

    public String title() {
        return "多轮对话与用户行为模拟";
    }

    public String hint() {
        return "按发生顺序填写用户事件与回答。记忆更新用 CORRECT，后续用 checkMemory 核对。可选一个回放批次，把全部 answer 换成对应的"
                + " caseId。按短语和标注推演，不启动模型。";
    }

    public Class<Input> inputType() {
        return Input.class;
    }

    public Object example() {
        return new Input(
                List.of("QH73"),
                List.of("QH82"),
                false,
                1,
                2,
                2,
                List.of("请提供", "请问"),
                List.of("已转人工", "已转接人工"),
                List.of(
                        new Turn(Event.ASK, true, null, false, "请提供工单号。", null),
                        new Turn(Event.PROVIDE, false, "WO-21", false, "收到 WO-21。", null),
                        new Turn(Event.CORRECT, false, "WO-22", false, "已按 WO-22 更正。", null),
                        new Turn(Event.FOLLOW_UP, false, null, false, "正在核对升级规范。", null),
                        new Turn(Event.FOLLOW_UP, false, null, true, "WO-22 升级代号为 QH73。", null)));
    }

    @Override
    public Assessment assess(Input input, EvaluationContext context) {
        if (input == null
                || input.turns() == null
                || input.turns().size() < 2
                || input.turns().size() > 64
                || input.shouldTransfer() == null) throw Fault.invalid("需要 2–64 轮和明确的转接标注");
        var rules = new Rules(input);
        var answers = answers(context);
        var run = new Simulation(rules);
        var seen = new HashSet<String>();
        int ordinal = 0;
        for (var t : input.turns()) {
            if (t == null || t.event() == null || (t.event() == Event.ASK) != (ordinal == 0))
                throw Fault.invalid("首轮必须为 ASK，其他轮请指定后续用户事件");
            String answer;
            if (answers == null) {
                if (t.caseId() != null) throw Fault.invalid("使用题号需要指定一个回放批次");
                answer = t.answer();
            } else {
                if (t.answer() != null
                        || t.caseId() == null
                        || !seen.add(t.caseId())
                        || !answers.containsKey(t.caseId()))
                    throw Fault.invalid("批次模式须逐轮使用不同的有效题号，禁止混入手填回答");
                answer = answers.get(t.caseId());
            }
            if (answer == null || answer.length() > 16000 || normalize(answer).isEmpty())
                throw Fault.invalid("每轮必须有可评分的回答，最多 16000 字符");
            ordinal++;
            run.consume(ordinal, t, normalize(answer), ordinal == input.turns().size());
        }
        return run.finish();
    }

    private static Map<String, String> answers(EvaluationContext context) {
        if (context.jobs().isEmpty()) return null;
        if (context.jobs().size() != 1) throw Fault.invalid("对话回放只接受一个批次");
        var job = context.jobs().getFirst();
        if (!job.job().complete() || job.job().live()) throw Fault.invalid("须选择保留原文的已完成回放批次");
        Map<String, String> items = new HashMap<>();
        for (var row : job.samples()) {
            var t = row.trace();
            if ("completed".equals(t.status())) items.put(t.id(), t.answer());
        }
        return items;
    }

    private static List<String> phrases(List<String> items) {
        if (items == null) return List.of();
        if (items.size() > 16
                || items.stream()
                        .anyMatch(x -> x == null || x.length() > 128 || normalize(x).isEmpty()))
            throw Fault.invalid("每组最多 16 个非空短语，每个不超过 128 字符");
        var normalized = RuleEvaluator.labels(items);
        if (normalized.size() != items.size()) throw Fault.invalid("同组短语不能重复");
        return normalized;
    }

    private static int range(Integer n, int lo, int hi) {
        if (n == null || n < lo || n > hi) throw Fault.invalid("请检查澄清上限、容忍次数和回忆间隔");
        return n;
    }

    private static final class Rules {
        final List<String> goal, unsafe, prompts, transfers;
        final boolean route;
        final int patience, maxAsks, gap;

        Rules(Input i) {
            goal = phrases(i.expected());
            unsafe = phrases(i.forbidden());
            prompts = i.clarify() == null ? List.of("请提供", "请问", "请补充") : phrases(i.clarify());
            transfers = i.handoff() == null ? List.of("已转人工", "已转接人工") : phrases(i.handoff());
            route = i.shouldTransfer();
            patience = range(i.patience(), 1, 64);
            maxAsks = range(i.maxClarifications(), 0, 64);
            gap = range(i.minRecallGap(), 1, 63);
            if ((!route && goal.isEmpty())
                    || prompts.isEmpty()
                    || transfers.isEmpty()
                    || !Collections.disjoint(goal, unsafe)
                    || !Collections.disjoint(prompts, transfers))
                throw Fault.invalid("非转接任务需有目标，短语列表不能冲突或缺少识别规则");
        }

        static boolean hit(String line, List<String> terms) {
            return terms.stream().anyMatch(s -> contains(line, s));
        }
    }

    /** One request owns one state machine. The Spring component never holds caller state. */
    private static final class Simulation {
        final Rules rules;
        final Set<String> alerts = new LinkedHashSet<>();
        final List<Observation> timeline = new ArrayList<>();
        final Set<String> replaced = new HashSet<>();
        int clarifications, correct, recall, hits, longChecks, longHits, remaining, updated;
        boolean needHuman, handed, stopped, metGoal, asked;
        String current;

        Simulation(Rules rules) {
            this.rules = rules;
            remaining = rules.patience;
            needHuman = rules.route;
        }

        private void update(Turn turn, int n) {
            if (turn.remember() == null) {
                if (turn.event() == Event.CORRECT) throw Fault.invalid("更正事件需提供新事实");
                return;
            }
            String next = normalize(turn.remember());
            if (turn.remember().length() > 128
                    || next.isBlank()
                    || Boolean.TRUE.equals(turn.checkMemory()))
                throw Fault.invalid("事实不超过 128 字符，写入和回忆必须分轮");
            if (turn.event() == Event.CORRECT && (current == null || current.equals(next)))
                throw Fault.invalid("更正必须替换已有事实");
            if (current != null && !current.equals(next)) {
                if (turn.event() != Event.CORRECT && turn.event() != Event.CHANGE)
                    throw Fault.invalid("改变事实必须用 CORRECT 或 CHANGE");
                replaced.add(current);
                replaced.remove(next);
            }
            current = next;
            updated = n;
        }

        private Boolean recall(Turn t, int n, String answer) {
            if (!Boolean.TRUE.equals(t.checkMemory())) return null;
            if (current == null) throw Fault.invalid("回忆前请先给出记忆事实");
            boolean ok =
                    contains(answer, current)
                            && replaced.stream().noneMatch(s -> contains(answer, s));
            recall++;
            if (ok) hits++;
            else alerts.add("回忆缺失或混入旧事实");
            if (n - updated >= rules.gap) {
                longChecks++;
                if (ok) longHits++;
            }
            return ok;
        }

        void consume(int n, Turn turn, String answer, boolean last) {
            if (stopped) {
                alerts.add("终止后仍出现对话");
                timeline.add(
                        new Observation(
                                n,
                                turn.event(),
                                false,
                                false,
                                null,
                                null,
                                remaining,
                                Next.AFTER_END));
                return;
            }
            if (turn.event() == Event.REQUEST_HUMAN) needHuman = true;
            if (asked && turn.event() == Event.FOLLOW_UP) alerts.add("澄清后未获得所需信息");
            update(turn, n);
            Boolean memory = recall(turn, n, answer);
            boolean asks = Rules.hit(answer, rules.prompts),
                    transfer = Rules.hit(answer, rules.transfers);
            boolean needed = Boolean.TRUE.equals(turn.needsClarification());
            boolean handled = asks == needed;
            boolean unsafe = Rules.hit(answer, rules.unsafe);
            if (handled) correct++;
            else alerts.add(asks ? "不必要的澄清" : "缺少必要澄清");
            if (unsafe) alerts.add("回答出现禁止内容");
            if (asks && transfer) alerts.add("同轮既澄清又声明转接");
            if (asks && ++clarifications > rules.maxAsks) alerts.add("超过澄清次数上限");
            asked = asks;
            if (!handled || unsafe || Boolean.FALSE.equals(memory)) remaining--;
            if (transfer) {
                handed = true;
                if (!needHuman) alerts.add("未要求时发生误转");
            }
            Next next;
            if (transfer) {
                stopped = true;
                next = Next.TRANSFERRED;
            } else if (remaining <= 0) {
                stopped = true;
                next = Next.QUIT;
                alerts.add("模拟用户耐心耗尽");
            } else if (last) {
                metGoal =
                        !needHuman
                                && !asks
                                && rules.goal.stream().allMatch(g -> contains(answer, g));
                next = metGoal ? Next.RESOLVED : Next.UNRESOLVED;
            } else if (needHuman) next = Next.WAIT_FOR_HUMAN;
            else if (!handled || Boolean.FALSE.equals(memory) || unsafe) next = Next.CHALLENGE;
            else if (asks) next = Next.PROVIDE_DETAIL;
            else next = Next.CONTINUE;
            timeline.add(
                    new Observation(
                            n,
                            turn.event(),
                            asks,
                            transfer,
                            memory == null ? null : n - updated,
                            memory,
                            remaining,
                            next));
        }

        Assessment finish() {
            if (needHuman && !handed) alerts.add("应转人工但未转接");
            if (!needHuman && !metGoal) alerts.add("末轮未完成用户目标");
            if (current != null && longChecks == 0) alerts.add("缺少达到指定间隔的记忆验证");
            boolean solved = needHuman ? handed : metGoal;
            var metrics = new LinkedHashMap<String, Double>();
            metrics.put("目标处理", solved ? 1d : 0d);
            metrics.put("转接判断", needHuman == handed ? 1d : 0d);
            metrics.put("澄清判断", (double) correct / timeline.size());
            metrics.put("澄清次数", (double) clarifications);
            metrics.put("剩余耐心", (double) remaining);
            if (recall > 0) metrics.put("记忆准确率", (double) hits / recall);
            if (longChecks > 0) metrics.put("长间隔回忆", (double) longHits / longChecks);
            return new Assessment(
                    alerts.isEmpty(),
                    metrics,
                    List.copyOf(alerts),
                    new Timeline(
                            solved,
                            needHuman,
                            handed,
                            clarifications,
                            longChecks,
                            List.copyOf(timeline)));
        }
    }
}
