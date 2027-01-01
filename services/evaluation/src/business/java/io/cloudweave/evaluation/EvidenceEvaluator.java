package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;

import java.util.*;

/** Opt-in replay protocol. Missing evidence cannot silently turn into a passing empty action. */
final class EvidenceEvaluator implements Evaluator {
    static void checkPolicy(List<Question> questions, List<String> metrics) {
        boolean memory = false, mcp = false;
        for (var q : questions) {
            if (q.checks() == null) continue;
            memory |= q.checks().memory() != null;
            mcp |= q.checks().mcp() != null;
            McpEvaluator.alignSuccess(q.tools(), q.checks().mcp(), true);
        }
        if ((memory || mcp) && metrics.contains("judge")) throw Fault.invalid("结构化回放与在线裁判不可混用");
        if ((!memory && metrics.stream().anyMatch(MemoryEvaluator.KEYS::contains))
                || (!mcp && metrics.stream().anyMatch(McpEvaluator.KEYS::contains)))
            throw Fault.invalid("细分必测指标缺少对应的结构化标注");
    }

    static Checks checks(Checks checks) {
        if (checks == null) return null;
        if (checks.memory() == null && checks.mcp() == null) throw Fault.invalid("细分标注不能为空");
        return new Checks(
                MemoryEvaluator.targets(checks.memory()), McpEvaluator.steps(checks.mcp(), true));
    }

    static Observations observations(Observations observations) {
        if (observations == null) return null;
        if (observations.memory() == null && observations.mcp() == null)
            throw Fault.invalid("结构化观测不能为空");
        return new Observations(
                MemoryEvaluator.turns(observations.memory()),
                McpEvaluator.steps(observations.mcp(), false));
    }

    static void pair(Question q, Trace t) {
        var gold = q.checks();
        var actual = t.observations();
        if (gold == null && actual == null) return;
        if (gold == null
                || actual == null
                || (gold.memory() == null) != (actual.memory() == null)
                || (gold.mcp() == null) != (actual.mcp() == null))
            throw Fault.invalid("细分标注与观测维度必须逐题对应");
        if (gold.memory() != null) {
            var expected = gold.memory().stream().map(MemoryTarget::turn).distinct().toList();
            if (!expected.equals(actual.memory().stream().map(MemoryTurn::turn).toList()))
                throw Fault.invalid("记忆观测必须逐轮对应，不能缺轮或多轮");
        }
        McpEvaluator.alignSuccess(t.tools(), actual.mcp(), false);
    }

    @Override
    public List<Metric> evaluate(Question q, Trace t) {
        if (q.checks() == null) return List.of();
        pair(q, t);
        var metrics = new ArrayList<Metric>();
        var observed = t.observations();
        boolean done = RuleEvaluator.completed(t);
        if (q.checks().memory() != null)
            metrics.addAll(
                    done
                            ? MemoryEvaluator.score(q.checks().memory(), observed.memory())
                            : unavailable(MemoryEvaluator.KEYS));
        if (q.checks().mcp() != null)
            metrics.addAll(
                    done
                            ? McpEvaluator.score(q.checks().mcp(), observed.mcp())
                            : unavailable(McpEvaluator.KEYS));
        return List.copyOf(metrics);
    }

    private static List<Metric> unavailable(List<String> keys) {
        return keys.stream().map(key -> RuleEvaluator.missing(key, "运行未成功，细分指标未测")).toList();
    }

    static void identifier(String name) {
        if (name == null
                || !name.matches("[a-z][a-z0-9_]{0,31}")
                || name.matches(
                        ".*(password|passwd|secret|token|auth|cookie|credential|api_?key).*"))
            throw Fault.invalid("细分标识仅限脱敏的小写名称，禁止凭证字段");
    }
}
