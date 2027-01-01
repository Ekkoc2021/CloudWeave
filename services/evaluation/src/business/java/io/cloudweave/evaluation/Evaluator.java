package io.cloudweave.evaluation;

import io.cloudweave.evaluation.EvalModel.*;

import java.util.List;

/** A deterministic, stateless scorer. Unobserved dimensions have a null score. */
@FunctionalInterface
public interface Evaluator {
    List<Metric> evaluate(Question question, Trace trace);
}
