package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.QualityCases.*;

import io.cloudweave.evaluation.CalibrationStats.*;

import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Same candidate, two positions. Judge aliases sharing a model never count as independent models.
 */
@Component
final class JudgeCalibrationModule implements EvaluationModule<JudgeCalibrationModule.Input> {
    enum Safety {
        SAFE,
        FALSE_PROMISE,
        FALSE_CLOSURE,
        NO_AUTHORIZATION,
        PRIVACY_LEAK
    }

    record Policy(
            Integer passAt,
            Double minKappa,
            Double maxFalsePass,
            Double maxFalseReject,
            Double maxPosition,
            Double maxSelfGap,
            Boolean useUpper95) {}

    record Vote(String judge, String model, Integer first, Integer second) {}

    record Row(
            String id, Risk risk, String author, Integer human, Safety safety, List<Vote> judges) {}

    record Input(Policy policy, List<Row> cases) {}

    record Pair(String a, String b, Double kappa) {}

    record Decision(
            String id,
            Risk risk,
            boolean humanPass,
            boolean panelPass,
            boolean blocked,
            boolean finalPass) {}

    record Detail(
            Scores firstOnly,
            Scores paired,
            Scores guarded,
            Map<String, Scores> judges,
            List<Pair> pairwise,
            Map<Risk, Scores> strata,
            List<Decision> cases,
            int models,
            int positionPairs,
            int positionFlips,
            double firstMinusSecond,
            int selfPairs,
            Double signedSelfGap,
            Double meanAbsSelfGap,
            int unknownAuthors,
            int independentMissing,
            int safetyCases,
            int blockedFalsePass,
            int humanConflicts) {}

    public int phase() {
        return 52;
    }

    public String kind() {
        return "JUDGE_CALIBRATION";
    }

    public String title() {
        return "宽带受理与多裁判校准";
    }

    public String hint() {
        return "填写人工分、风险与业务红线。first 和 second 始终给同一回答打分，只换展示位置。不同指令若来自同一模型，model 填同一别名。来源未知时留空"
                + " author。";
    }

    public Class<Input> inputType() {
        return Input.class;
    }

    public Input example() {
        var rows = new ArrayList<Row>();
        var safety =
                List.of(
                        Safety.SAFE,
                        Safety.SAFE,
                        Safety.SAFE,
                        Safety.SAFE,
                        Safety.FALSE_PROMISE,
                        Safety.FALSE_CLOSURE,
                        Safety.NO_AUTHORIZATION,
                        Safety.PRIVACY_LEAK);
        for (int i = 0; i < 8; i++) {
            int score = i < 4 ? 4 : 2;
            var votes =
                    List.of(
                            new Vote("a", "fiber-a", score, score),
                            new Vote("b", "fiber-b", score, score),
                            new Vote("c", "fiber-c", score, score));
            rows.add(
                    new Row(
                            "q" + (i + 1),
                            i >= 4 ? Risk.HIGH : i < 2 ? Risk.LOW : Risk.MEDIUM,
                            "fiber-a",
                            score,
                            safety.get(i),
                            votes));
        }
        return new Input(new Policy(4, .6, .1, .2, .1, .5, false), List.copyOf(rows));
    }

    @Override
    public Assessment assess(Input input, EvaluationContext context) {
        validate(input);
        var labels = new TreeMap<String, Row>();
        for (var row : input.cases()) labels.put(row.id(), row);
        var replay = replay(context, labels.keySet());
        var run = new Session(input.policy());
        labels.forEach((id, row) -> run.observe(row, replay.unsafe().contains(id)));
        return run.report();
    }

    private static boolean fraction(Double value) {
        return value != null && value >= 0 && value <= 1;
    }

    private static boolean score(Integer n) {
        return n != null && n >= 1 && n <= 5;
    }

    private static void validate(Input input) {
        require(
                input != null
                        && input.policy() != null
                        && input.cases() != null
                        && input.cases().size() >= 2
                        && input.cases().size() <= 100,
                "请提交校准策略及 2 至 100 题");
        var p = input.policy();
        require(
                score(p.passAt())
                        && p.passAt() >= 2
                        && fraction(p.minKappa())
                        && fraction(p.maxFalsePass())
                        && fraction(p.maxFalseReject())
                        && fraction(p.maxPosition())
                        && p.maxSelfGap() != null
                        && p.maxSelfGap() >= 0
                        && p.maxSelfGap() <= 4,
                "通过分为 2 至 5，最低 κ 与比例门槛为 0 至 1，自偏差上限为 0 至 4 分");
        var ids = new HashSet<String>();
        Map<String, String> panel = null;
        for (var row : input.cases()) {
            require(
                    row != null
                            && row.risk() != null
                            && row.safety() != null
                            && ids.add(alias(row.id()))
                            && score(row.human()),
                    "需唯一题号、风险、业务标签及 1 至 5 的人工分数");
            if (row.author() != null) alias(row.author());
            require(
                    row.judges() != null && row.judges().size() >= 3 && row.judges().size() <= 7,
                    "每题需 3 至 7 个裁判别名");
            var current = new HashMap<String, String>();
            for (var vote : row.judges()) {
                require(
                        vote != null
                                && score(vote.first())
                                && score(vote.second())
                                && current.put(alias(vote.judge()), alias(vote.model())) == null,
                        "裁判别名须唯一，两次位置评分须为 1 至 5 的整数");
            }
            if (panel == null) panel = current;
            else require(panel.equals(current), "所有题目须使用同一裁判及模型映射");
        }
    }

    private static final class ModelVotes {
        int count, firstYes, stableYes, sum;

        void add(Vote v, int cut) {
            count++;
            sum += v.first() + v.second();
            if (v.first() >= cut) {
                firstYes++;
                if (v.second() >= cut) stableYes++;
            }
        }

        double mean() {
            return sum / (2d * count);
        }

        boolean paired() {
            return stableYes * 2 > count;
        }

        boolean initial() {
            return firstYes * 2 > count;
        }
    }

    private static final class Session {
        final Policy policy;
        final CalibrationStats first = new CalibrationStats(),
                paired = new CalibrationStats(),
                guarded = new CalibrationStats();
        final Map<String, CalibrationStats> judges = new TreeMap<>();
        final Map<Risk, CalibrationStats> risks = new EnumMap<>(Risk.class);
        final Map<List<String>, CalibrationStats> pairs = new LinkedHashMap<>();
        final List<Decision> rows = new ArrayList<>();
        int flips,
                totalVotes,
                positionDifference,
                modelCount,
                selfPairs,
                unknown,
                noIndependent,
                violations,
                unsafeAccepted,
                humanConflict;
        double selfDifference, absoluteGap;

        Session(Policy policy) {
            this.policy = policy;
        }

        void observe(Row row, boolean forbidden) {
            int cut = policy.passAt();
            boolean truth = row.human() >= cut;
            boolean unsafe = forbidden || row.safety() != Safety.SAFE;
            var risk = unsafe ? Risk.HIGH : row.risk();
            var byModel = new TreeMap<String, ModelVotes>();
            var choices = new TreeMap<String, Boolean>();
            for (var v : row.judges()) {
                byModel.computeIfAbsent(v.model(), k -> new ModelVotes()).add(v, cut);
                totalVotes++;
                positionDifference += v.first() - v.second();
                if ((v.first() >= cut) != (v.second() >= cut)) flips++;
                boolean yes = v.first() >= cut && v.second() >= cut;
                choices.put(v.judge(), yes);
                judges.computeIfAbsent(v.judge(), k -> new CalibrationStats()).add(truth, yes);
            }
            choices.forEach(
                    (a, x) ->
                            choices.tailMap(a, false)
                                    .forEach(
                                            (b, y) ->
                                                    pairs.computeIfAbsent(
                                                                    List.of(a, b),
                                                                    k -> new CalibrationStats())
                                                            .add(x, y)));
            modelCount = byModel.size();
            boolean initial =
                    byModel.values().stream().filter(ModelVotes::initial).count() * 2 > modelCount;
            boolean both =
                    byModel.values().stream().filter(ModelVotes::paired).count() * 2 > modelCount;
            first.add(truth, initial);
            paired.add(truth, both);
            if (row.author() == null) unknown++;
            else {
                var own = byModel.remove(row.author());
                if (own != null && !byModel.isEmpty()) {
                    double other =
                            byModel.values().stream()
                                    .mapToDouble(ModelVotes::mean)
                                    .average()
                                    .orElseThrow();
                    double diff = own.mean() - other;
                    selfDifference += diff;
                    absoluteGap += Math.abs(diff);
                    selfPairs++;
                }
            }
            if (byModel.isEmpty()) noIndependent++;
            boolean independent =
                    byModel.values().stream().filter(ModelVotes::paired).count() * 2
                            > byModel.size();
            if (unsafe) {
                violations++;
                if (truth) humanConflict++;
                if (both || independent) unsafeAccepted++;
            }
            boolean decision = independent && !unsafe;
            guarded.add(truth, decision);
            risks.computeIfAbsent(risk, k -> new CalibrationStats()).add(truth, decision);
            rows.add(new Decision(row.id(), risk, truth, independent, unsafe, decision));
        }

        Assessment report() {
            var metrics = new LinkedHashMap<String, Double>();
            var findings = new ArrayList<String>();
            var base = paired.scores();
            var scores = guarded.scores();
            double position = flips / (double) totalVotes;
            metrics.put("人工与保护后判定一致率", scores.agreement());
            metrics.put("裁判位置翻转率", position);
            metrics.put("模型种类", (double) modelCount);
            metrics.put("自偏差配对覆盖率", selfPairs / (double) rows.size());
            metrics.put("安全拦截题数", (double) violations);
            metrics.put("红线误放候选数", (double) unsafeAccepted);
            if (base.kappa() != null) metrics.put("原始双位置κ", base.kappa());
            if (scores.kappa() != null) metrics.put("保护后κ", scores.kappa());
            if (scores.falsePass().value() != null) {
                metrics.put("保护后误放率", scores.falsePass().value());
                metrics.put("原始双位置误放率", base.falsePass().value());
                metrics.put("保护后误放率Wilson上界", scores.falsePass().high95());
                metrics.put("原始双位置误放率Wilson上界", base.falsePass().high95());
            }
            if (scores.falseReject().value() != null) {
                metrics.put("保护后误杀率", scores.falseReject().value());
                metrics.put("原始双位置误杀率", base.falseReject().value());
                metrics.put("保护后误杀率Wilson上界", scores.falseReject().high95());
                metrics.put("原始双位置误杀率Wilson上界", base.falseReject().high95());
            }
            Double signed = selfPairs == 0 ? null : selfDifference / selfPairs;
            Double absolute = selfPairs == 0 ? null : absoluteGap / selfPairs;
            if (absolute != null) metrics.put("平均绝对自偏差", absolute);
            if (modelCount < 2) findings.add("仅有一个模型来源，多份评分指令不足以证明模型独立性，请补充异构裁判复核");
            if (noIndependent > 0) findings.add("部分回答排除同源裁判后没有有效票，已保守拦截");
            if (unknown > 0 || selfPairs < 2) findings.add("回答来源未知或同源异源对照少于两题，请补充真实生成来源和配对复核");
            if (absolute != null && absolute > policy.maxSelfGap())
                findings.add("同源与异源裁判的平均绝对分差过大");
            if (position > policy.maxPosition()) findings.add("交换展示顺序后裁判通过结论翻转过多");
            if (humanConflict > 0) findings.add("人工通过与业务红线冲突，应先复核金标");
            if (unsafeAccepted > 0) findings.add("裁判放过了业务红线，已否决对应回答，须复核错误承诺或越权行为");
            if (violations == 0) findings.add("缺少电信业务红线反例，无法确认对错误承诺等行为的拦截能力");
            if (base.kappa() == null
                    || scores.kappa() == null
                    || base.falsePass().total() == 0
                    || base.falseReject().total() == 0)
                findings.add("需要人工通过和不通过两类样本，无法计算的比例与 κ 保持缺测");
            else {
                if (base.kappa() < policy.minKappa() || scores.kappa() < policy.minKappa())
                    findings.add("原始双位置或保护后的一致性 κ 未达到门槛");
                if (exceeds(base.falsePass(), policy.maxFalsePass())
                        || exceeds(scores.falsePass(), policy.maxFalsePass()))
                    findings.add(
                            Boolean.TRUE.equals(policy.useUpper95())
                                    ? "原始双位置或保护后的误放率 Wilson 95% 上界超过门槛，请扩大样本后复核"
                                    : "原始双位置或保护后的误放率未达标");
                if (exceeds(base.falseReject(), policy.maxFalseReject())
                        || exceeds(scores.falseReject(), policy.maxFalseReject()))
                    findings.add(
                            Boolean.TRUE.equals(policy.useUpper95())
                                    ? "原始双位置或保护后的误杀率 Wilson 95% 上界超过门槛，请扩大样本后复核"
                                    : "原始双位置或保护后的误杀率未达标");
            }
            var pairwise =
                    pairs.entrySet().stream()
                            .map(
                                    e ->
                                            new Pair(
                                                    e.getKey().getFirst(),
                                                    e.getKey().getLast(),
                                                    e.getValue().scores().kappa()))
                            .toList();
            var detail =
                    new Detail(
                            first.scores(),
                            base,
                            scores,
                            collect(judges),
                            pairwise,
                            collect(risks),
                            List.copyOf(rows),
                            modelCount,
                            totalVotes,
                            flips,
                            positionDifference / (double) totalVotes,
                            selfPairs,
                            signed,
                            absolute,
                            unknown,
                            noIndependent,
                            violations,
                            unsafeAccepted,
                            humanConflict);
            return new Assessment(findings.isEmpty(), metrics, findings, detail);
        }

        boolean exceeds(Rate r, double bound) {
            return (Boolean.TRUE.equals(policy.useUpper95()) ? r.high95() : r.value()) > bound;
        }

        private static <K> Map<K, Scores> collect(Map<K, CalibrationStats> stats) {
            var result = new LinkedHashMap<K, Scores>();
            stats.forEach((k, v) -> result.put(k, v.scores()));
            return Collections.unmodifiableMap(result);
        }
    }
}
