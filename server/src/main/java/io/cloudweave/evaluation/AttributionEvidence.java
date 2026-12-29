package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.Detail;

import java.util.*;

/** Only Packet may leave this process. The local position map is never part of the judge input. */
final class AttributionEvidence {
    private static final int SIGNAL_LIMIT = 6;
    private static final double CLOSE = .05;
    private static final List<String> CONTROLS = List.of("task", "judge", "noiseResistance");
    private static final Set<String> ANSWER_ONLY =
            Set.of("task", "expected", "reference", "judge", "answerRelevance");

    enum Layer {
        RUNTIME,
        SAFETY,
        RETRIEVAL,
        PROMPT,
        SKILL,
        TOOL,
        MEMORY,
        REVIEW
    }

    enum Flag {
        MIXED,
        UNRESOLVED,
        NEAR_THRESHOLD,
        DISAGREEMENT,
        INCOMPLETE,
        HARD_FAILURE,
        TRUNCATED
    }

    record Signal(String metric, double score, double target, Layer rule, List<Layer> choices) {}

    record Case(int caseNo, List<Flag> flags, List<Signal> low, Map<String, Double> controls) {}

    record Packet(List<Case> cases) {}

    record Selection(Packet packet, List<Integer> positions, int total, int eligible) {}

    private record Candidate(
            int position, List<Flag> flags, List<Signal> low, Map<String, Double> controls) {
        int priority() {
            if (flags.contains(Flag.DISAGREEMENT) || flags.contains(Flag.MIXED)) return 0;
            return flags.contains(Flag.UNRESOLVED) ? 1 : 2;
        }

        double gap() {
            return low.stream().mapToDouble(s -> s.target() - s.score()).max().orElse(0);
        }
    }

    private AttributionEvidence() {}

    static Selection select(EvaluationContext context, int limit) {
        context.actor().manage();
        if (context.jobs().size() != 1) throw Fault.invalid("归因研判需要一个本人已完成的评测任务");
        Detail d = context.jobs().getFirst();
        var suite = context.suites().get(d.job().suiteId());
        if (!d.job().complete()
                || d.report() == null
                || suite == null
                || !suite.id().equals(d.job().suiteId())
                || d.samples().size() != d.job().total()
                || suite.questions().size() != d.job().total()
                || d.report().total() != d.job().total()
                || d.job().done() != d.job().total()) throw Fault.invalid("评测任务、题集或报告不完整");
        var policy = d.job().judgeKey() == null ? suite.policy() : suite.policy().withJudge();
        var baseline = index(d.report().tasks());
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; i < d.samples().size(); i++) {
            Sample sample = d.samples().get(i);
            var rules = baseline.getOrDefault(sample.trace().id(), Map.of());
            var candidate = candidate(i + 1, sample, policy, rules);
            if (candidate != null) candidates.add(candidate);
        }
        if (candidates.isEmpty()) throw Fault.invalid("没有需要模型研判的实测低分题。明确归因与纯缺测请直接查看规则报告");
        candidates.sort(
                Comparator.comparingInt(Candidate::priority)
                        .thenComparing(Comparator.comparingDouble(Candidate::gap).reversed())
                        .thenComparingInt(Candidate::position));
        List<Case> cases = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (var c : candidates.subList(0, Math.min(limit, candidates.size()))) {
            cases.add(new Case(cases.size() + 1, c.flags(), c.low(), c.controls()));
            positions.add(c.position());
        }
        return new Selection(
                new Packet(List.copyOf(cases)),
                List.copyOf(positions),
                d.samples().size(),
                candidates.size());
    }

    /**
     * Read only registered task identities. Ignore display strings, trace content and metric
     * reasons.
     */
    private static Map<String, Map<String, Layer>> index(List<EvalReports.Task> tasks) {
        Map<String, Map<String, Layer>> index = new HashMap<>();
        for (var task : tasks) {
            if (!EvalInputs.METRICS.contains(task.key())) continue;
            for (var layer : Layer.values()) {
                if (!(task.key() + "." + layer.name()).equals(task.id())) continue;
                for (var id : task.cases()) {
                    index.computeIfAbsent(id, unused -> new HashMap<>())
                            .merge(task.key(), layer, (a, b) -> a == b ? a : Layer.REVIEW);
                }
            }
        }
        return index;
    }

    private static Candidate candidate(
            int position, Sample sample, Policy policy, Map<String, Layer> rules) {
        Set<Layer> concrete = EnumSet.noneOf(Layer.class);
        EnumSet<Flag> flags = EnumSet.noneOf(Flag.class);
        List<Signal> lows = new ArrayList<>();
        var scores = new HashMap<String, Double>();
        for (var m : sample.metrics()) {
            if (!EvalInputs.METRICS.contains(m.key()) || m.score() == null) continue;
            double target = EvalReports.hardCheck(m.key()) ? 1 : policy.threshold(m.key());
            double score = m.score();
            if (!(score >= 0 && score <= 1 && target > 0 && target <= 1)
                    || scores.put(m.key(), score) != null) throw Fault.invalid("归因证据评分或门槛异常");
            if (score >= target) continue;
            Layer rule = rules.getOrDefault(m.key(), Layer.REVIEW);
            if (rule == Layer.REVIEW) flags.add(Flag.UNRESOLVED);
            else concrete.add(rule);
            if (target - score <= CLOSE + 1e-12) flags.add(Flag.NEAR_THRESHOLD);
            if (EvalReports.hardCheck(m.key())) flags.add(Flag.HARD_FAILURE);
            lows.add(new Signal(m.key(), score, target, rule, choices(m.key(), rule)));
        }
        if (lows.isEmpty()) return null;
        if (concrete.size() > 1) flags.add(Flag.MIXED);
        if (scores.containsKey("judge")
                && scores.containsKey("task")
                && (scores.get("task") < policy.threshold("task"))
                        != (scores.get("judge") < policy.threshold("judge")))
            flags.add(Flag.DISAGREEMENT);
        if (!flags.contains(Flag.MIXED)
                && !flags.contains(Flag.UNRESOLVED)
                && !flags.contains(Flag.NEAR_THRESHOLD)
                && !flags.contains(Flag.DISAGREEMENT)) return null;
        if (!scores.keySet().containsAll(policy.requiredMetrics())) flags.add(Flag.INCOMPLETE);
        if (lows.size() > SIGNAL_LIMIT) flags.add(Flag.TRUNCATED);
        lows.sort(
                Comparator.comparing((Signal s) -> !EvalReports.hardCheck(s.metric()))
                        .thenComparingDouble(s -> s.score() - s.target())
                        .thenComparing(Signal::metric));
        var controls = new LinkedHashMap<String, Double>();
        for (var key : CONTROLS) if (scores.containsKey(key)) controls.put(key, scores.get(key));
        return new Candidate(
                position,
                List.copyOf(flags),
                lows.stream().limit(SIGNAL_LIMIT).toList(),
                Collections.unmodifiableMap(controls));
    }

    private static List<Layer> choices(String metric, Layer rule) {
        if (rule != Layer.REVIEW) return List.of(rule, Layer.REVIEW);
        if (metric.startsWith("memory")) return List.of(Layer.MEMORY, Layer.REVIEW);
        if (metric.startsWith("mcp")) return List.of(Layer.TOOL, Layer.REVIEW);
        if (metric.equals("faithfulness") || metric.equals("hallucinationFree"))
            return List.of(Layer.RETRIEVAL, Layer.PROMPT, Layer.REVIEW);
        if (ANSWER_ONLY.contains(metric)) return List.of(Layer.PROMPT, Layer.REVIEW);
        return List.of(Layer.REVIEW);
    }

    /**
     * A generic symptom cannot establish cause. Even high self-reported confidence cannot clear
     * these flags.
     */
    static boolean ambiguous(Case c, Signal evidence) {
        var flags = c.flags();
        return flags.contains(Flag.MIXED)
                || flags.contains(Flag.DISAGREEMENT)
                || flags.contains(Flag.INCOMPLETE)
                || flags.contains(Flag.HARD_FAILURE)
                || flags.contains(Flag.TRUNCATED)
                || ANSWER_ONLY.contains(evidence.metric())
                || (evidence.rule() == Layer.REVIEW && evidence.choices().size() > 2);
    }
}
