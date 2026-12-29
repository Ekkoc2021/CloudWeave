package io.cloudweave.evaluation;

import io.cloudweave.evaluation.EvalModel.*;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Ordered, immutable registry. Every score has the same polarity (higher is better). Only trusted
 * application code may install evaluators. Never load names from a dataset.
 */
public final class EvalEngine {
    private static final Pattern KEY = Pattern.compile("[a-z][a-zA-Z0-9_]{0,47}");
    private final List<Evaluator> evaluators;

    public EvalEngine() {
        this(
                List.of(
                        new OutcomeEvaluator(),
                        new RagEvaluator(),
                        new BehaviorEvaluator(),
                        new EvidenceEvaluator()));
    }

    public EvalEngine(List<Evaluator> evaluators) {
        if (evaluators.isEmpty()) throw new IllegalArgumentException("至少需要一个评测器");
        this.evaluators = List.copyOf(evaluators);
    }

    public List<Metric> evaluate(Question q, Trace t) {
        if (!q.id().equals(t.id())) throw new IllegalArgumentException("题目与轨迹标识不一致");
        var seen = new HashSet<String>();
        var results = new ArrayList<Metric>();
        for (var evaluator : evaluators) {
            for (var m : evaluator.evaluate(q, t)) {
                if (m.key() == null
                        || !KEY.matcher(m.key()).matches()
                        || "judge".equals(m.key())
                        || Rubric.AXES.contains(m.key())
                        || !seen.add(m.key())) {
                    throw new IllegalArgumentException("评测指标名称无效、保留或重复");
                }
                if (m.score() != null
                        && (!Double.isFinite(m.score()) || m.score() < 0 || m.score() > 1))
                    throw new IllegalArgumentException("评测结果超出 0–1 范围");
                if (m.reason() == null || m.reason().isBlank())
                    throw new IllegalArgumentException("评测结果缺少依据");
                results.add(m);
            }
        }
        return List.copyOf(results);
    }

    /** Only the strict, independent score/reason contract is accepted on the live path. */
    public static Metric judge(String raw) {
        return GradeMath.judge(raw);
    }
}
