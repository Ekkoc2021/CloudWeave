package io.cloudweave.evaluation;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.evaluation.EvalModel.Metric;

import java.util.*;
import java.util.regex.Pattern;

/** Two deliberately separate trust boundaries: model text and provider token metadata. */
public final class GradeMath {
    private static final Pattern GRADE = Pattern.compile("[1-5]");

    private GradeMath() {}

    static Metric judge(String raw) {
        return scores(raw, false).getFirst();
    }

    public static List<Metric> scores(String raw, boolean rubric) {
        var reply = JudgeReply.parse(raw, rubric);
        List<Metric> result = new ArrayList<>();
        result.add(new Metric("judge", reply.grade() / 5d, reply.reason()));
        reply.dimensions().forEach((axis, grade) ->
                result.add(new Metric(axis, grade / 5d, reply.reason())));
        return List.copyOf(result);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("裁判结果不符合评分协议");
    }

    /**
     * E[grade | grade token in the supplied top-k] / 5, using natural log probabilities. Subtract
     * the largest log probability to keep very small probabilities representable.
     */
    public static double logprobScore(Map<Integer, Double> grades) {
        if (grades == null || grades.isEmpty() || grades.size() > 5) throw invalid();
        double max = Double.NEGATIVE_INFINITY;
        for (var e : grades.entrySet()) {
            if (e.getKey() == null
                    || e.getKey() < 1
                    || e.getKey() > 5
                    || e.getValue() == null
                    || !Double.isFinite(e.getValue())
                    || e.getValue() > 0) {
                throw invalid();
            }
            max = Math.max(max, e.getValue());
        }
        double mass = 0, weighted = 0;
        for (var e : grades.entrySet()) {
            double weight = Math.exp(e.getValue() - max);
            mass += weight;
            weighted += weight * e.getKey();
        }
        if (Math.exp(max) * mass > 1.00001) throw invalid();
        return Math.min(1, weighted / (5 * mass));
    }

    /**
     * Parse a provider response to a digit-only grading prompt, never a model-authored JSON answer.
     * Multiple token spellings of the same digit share probability mass.
     */
    public static Metric fromCompletion(String raw) {
        var choices = JudgeReply.object(raw, 65536).path("choices");
        if (!choices.isArray() || choices.size() != 1) throw invalid();
        var choice = choices.path(0);
        String digit = choice.path("message").path("content").asText("").strip();
        if (!choice.path("message").path("content").isTextual() || !GRADE.matcher(digit).matches())
            throw invalid();
        if (!choice.hasNonNull("logprobs"))
            return new Metric("judge", Integer.parseInt(digit) / 5d, "供应方未返回概率，使用单项分值");
        var tokens = choice.path("logprobs").path("content");
        if (!tokens.isArray() || tokens.size() > 16) throw invalid();
        JsonNode position = null;
        for (var token : tokens) {
            if (!token.path("token").isTextual()) throw invalid();
            String value = token.get("token").textValue().strip();
            if (value.isEmpty()) continue;
            if (!digit.equals(value) || position != null) throw invalid();
            position = token;
        }
        if (position == null) throw invalid();
        var alternatives = position.path("top_logprobs");
        if (!alternatives.isArray() || alternatives.size() > 64) throw invalid();
        var seen = new HashSet<String>();
        var grades = new TreeMap<Integer, Double>();
        double mass = 0;
        for (var item : alternatives) {
            var token = item.path("token");
            var probability = item.path("logprob");
            if (!token.isTextual() || !seen.add(token.textValue()) || !probability.isNumber())
                throw invalid();
            double log = probability.doubleValue();
            if (!Double.isFinite(log) || log > 0) throw invalid();
            mass += Math.exp(log);
            String grade = token.textValue().strip();
            if (GRADE.matcher(grade).matches())
                grades.merge(Integer.parseInt(grade), log, GradeMath::logSum);
        }
        if (mass > 1.00001 || !grades.containsKey(Integer.parseInt(digit))) throw invalid();
        return new Metric("judge", logprobScore(grades), "按供应方 top-k 中的分值概率归一化");
    }

    private static double logSum(double a, double b) {
        return Math.max(a, b) + Math.log1p(Math.exp(-Math.abs(a - b)));
    }
}
