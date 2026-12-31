package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.evaluation.EvalModel.*;

import java.util.*;

final class EvalInputs {
    private EvalInputs() {}

    static final Set<String> BASE = Set.of("execution", "task", "abstention");
    static final Set<String> METRICS =
            Set.of(
                    "execution",
                    "task",
                    "abstention",
                    "expected",
                    "safety",
                    "reference",
                    "hit",
                    "mrr",
                    "recall",
                    "wcp",
                    "ap",
                    "contextRelevance",
                    "faithfulness",
                    "hallucinationFree",
                    "noiseResistance",
                    "tools",
                    "planning",
                    "skills",
                    "memory",
                    "memoryUse",
                    "memoryAccuracy",
                    "memoryRelevance",
                    "memoryRecency",
                    "memoryConflict",
                    "memoryConsistency",
                    "mcpSelection",
                    "mcpArguments",
                    "mcpRecovery",
                    "mcpProtocol",
                    "mcpSequence",
                    "instructionFollowing",
                    "roleConsistency",
                    "clarity",
                    "answerRelevance",
                    "judge");

    record Draft(
            String key,
            String name,
            int expectedRevision,
            List<Question> questions,
            Policy policy) {
        Draft checked() {
            id(key);
            required(name, 80);
            if (expectedRevision < 0
                    || questions == null
                    || questions.isEmpty()
                    || questions.size() > 100) throw Fault.invalid("请提交 1–100 道题和有效修订号");
            var seen = new HashSet<String>();
            var result = new ArrayList<Question>();
            for (var q : questions) {
                if (q == null || !seen.add(q.id())) throw Fault.invalid("题目为空或题号重复");
                result.add(question(q));
            }
            if (policy == null
                    || !ratio(policy.minScore())
                    || policy.minScore() == 0
                    || !ratio(policy.minCoverage())
                    || policy.minCoverage() == 0
                    || !ratio(policy.maxDrop())
                    || policy.maxP95Ms() > 86_400_000
                    || policy.maxP95Ms() < 1
                    || policy.maxCostNano() < 1
                    || policy.maxCostNano() > 9_000_000_000_000_000L)
                throw Fault.invalid("评分和覆盖率应大于 0 且不超过 1，退化阈值为 0–1，成本与耗时门槛应为正数");
            var metrics = labels(policy.requiredMetrics());
            if (!metrics.containsAll(BASE) || !METRICS.containsAll(metrics))
                throw Fault.invalid("必测指标应包含 execution、task、abstention，且仅能使用已注册指标");
            var rubric = checkedRubric(policy.rubric(), policy.minScore());
            if (rubric == null && metrics.stream().anyMatch(Rubric.AXES::contains))
                throw Fault.invalid("分项评分须指定指令与角色标尺");
            if (rubric != null) {
                var keys = new LinkedHashSet<>(metrics);
                keys.add("judge");
                keys.addAll(Rubric.AXES);
                metrics = List.copyOf(keys);
            }
            EvidenceEvaluator.checkPolicy(result, metrics);
            if (metrics.contains("judge") && metrics.contains("memory"))
                throw Fault.invalid("在线裁判和回放记忆召回不能在同一题集必测");
            return new Draft(
                    key,
                    name.strip(),
                    expectedRevision,
                    List.copyOf(result),
                    new Policy(
                            policy.minScore(),
                            policy.minCoverage(),
                            policy.maxDrop(),
                            policy.maxP95Ms(),
                            policy.maxCostNano(),
                            metrics,
                            rubric));
        }
    }

    private static Rubric checkedRubric(Rubric input, double minScore) {
        if (input == null) return null;
        var minimums = input.minimums() == null ? Map.<String, Double>of() : input.minimums();
        minimums.forEach(
                (key, n) -> {
                    if (!Rubric.AXES.contains(key)
                            || n == null
                            || !Double.isFinite(n)
                            || n < minScore
                            || n > 1) throw Fault.invalid("分项门槛仅能上调至 1，不能低于题集最低分");
                });
        return new Rubric(
                required(input.instruction(), 400).strip(),
                required(input.role(), 240).strip(),
                Map.copyOf(minimums));
    }

    record Launch(
            UUID suiteId,
            String name,
            String agentKey,
            String judgeKey,
            List<Trace> traces,
            int priority,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    ExternalCapture external) {
        Launch(
                UUID suiteId,
                String name,
                String agentKey,
                String judgeKey,
                List<Trace> traces,
                int priority) {
            this(suiteId, name, agentKey, judgeKey, traces, priority, null);
        }

        boolean replay() {
            return agentKey == null;
        }

        Launch checked(List<Question> questions) {
            required(name, 80);
            if (priority < 0 || priority > 9 || suiteId == null) throw Fault.invalid("无效的评测优先级或题集");
            if (!replay()) {
                if (external != null) throw Fault.invalid("外部采集只能作为回放，不能指定平台助手");
                if (questions.stream().anyMatch(q -> q.checks() != null))
                    throw Fault.invalid("细分记忆与 MCP 仅支持带结构化观测的离线回放");
                Json.key(agentKey);
                if (judgeKey != null) {
                    Json.key(judgeKey);
                    if (judgeKey.equals(agentKey)) throw Fault.invalid("裁判助手必须独立");
                }
                if (traces != null && !traces.isEmpty()) throw Fault.invalid("在线评测不接受自报轨迹");
                return new Launch(suiteId, name.strip(), agentKey, judgeKey, null, priority);
            }
            if (judgeKey != null || traces == null || traces.size() != questions.size())
                throw Fault.invalid("回放必须逐题提供轨迹且禁止外部裁判");
            var rows = new HashMap<String, Trace>();
            for (var t : traces) {
                if (t == null || rows.putIfAbsent(t.id(), trace(t, external != null)) != null)
                    throw Fault.invalid("轨迹题号重复或为空");
            }
            var sorted = questions.stream().map(q -> rows.get(q.id())).toList();
            if (sorted.contains(null)) throw Fault.invalid("轨迹与题号不匹配");
            for (int i = 0; i < questions.size(); i++)
                EvidenceEvaluator.pair(questions.get(i), sorted.get(i));
            if (external != null
                    && "OPENAI_CHAT".equals(external.adapter())
                    && questions.stream().anyMatch(q -> q.checks() != null))
                throw Fault.invalid("纯对话无法提供记忆和 MCP 观测");
            if (external != null) external.validate(questions, sorted);
            return new Launch(suiteId, name.strip(), null, null, sorted, priority, external);
        }
    }

    private static Question question(Question q) {
        id(q.id());
        required(q.message(), 2000);
        var inputs = q.inputs() == null ? Map.<String, String>of() : q.inputs();
        if (inputs.size() > 32) throw Fault.invalid("业务参数数量过多");
        inputs.forEach(
                (k, v) -> {
                    if (k == null || !k.matches("[a-zA-Z][a-zA-Z0-9_]{0,47}"))
                        throw Fault.invalid("业务参数名不合法");
                    text(v, 512);
                });
        var expected = phrases(q.expected());
        var forbidden = phrases(q.forbidden());
        if (!q.abstain() && expected.isEmpty() && RuleEvaluator.normalize(q.reference()).isEmpty())
            throw Fault.invalid("非拒答题需提供预期短语或标准答案");
        if (!Collections.disjoint(RuleEvaluator.labels(expected), RuleEvaluator.labels(forbidden)))
            throw Fault.invalid("预期短语与禁用短语冲突");
        return new Question(
                q.id(),
                q.message(),
                Map.copyOf(inputs),
                expected,
                forbidden,
                labels(q.sources()),
                actions(q.tools()),
                actions(q.skills()),
                phrases(q.memories()),
                q.abstain(),
                q.reference() == null ? "" : text(q.reference(), 2000),
                EvidenceEvaluator.checks(q.checks()));
    }

    private static Trace trace(Trace t, boolean preserveUnknown) {
        id(t.id());
        if (t.runId() != null
                || !("completed".equals(t.status())
                        || "failed".equals(t.status())
                        || "cancelled".equals(t.status()))
                || t.latencyMs() < 0
                || t.latencyMs() > 86_400_000
                || t.tokens() < 0
                || t.tokens() > 1_000_000_000
                || t.costNano() < 0
                || t.costNano() > 9_000_000_000_000_000L)
            throw Fault.invalid("离线轨迹不可冒用平台运行号，状态或用量无效");
        var contexts = list(t.contexts(), 4000);
        var sources = list(t.sources(), 512);
        if (!contexts.isEmpty() && contexts.size() != sources.size())
            throw Fault.invalid("证据与来源必须逐项对齐");
        return new Trace(
                t.id(),
                t.answer() == null ? "" : text(t.answer(), 16000),
                sources,
                contexts,
                preserveUnknown && t.tools() == null ? null : list(t.tools(), 512),
                t.skills() == null ? null : list(t.skills(), 512),
                t.memories() == null ? null : list(t.memories(), 512),
                t.abstained(),
                t.latencyMs(),
                t.tokens(),
                t.costNano(),
                t.status(),
                null,
                EvidenceEvaluator.observations(t.observations()));
    }

    private static boolean ratio(double value) {
        return value >= 0 && value <= 1;
    }

    private static void id(String value) {
        if (value == null || !value.matches("[a-zA-Z][a-zA-Z0-9._-]{0,63}"))
            throw Fault.invalid("标识应以字母开头并不超过 64 位");
    }

    static String required(String value, int max) {
        if (text(value, max).isBlank() || RuleEvaluator.normalize(value).isBlank())
            throw Fault.invalid("必填文字不能为空");
        return value;
    }

    private static String text(String value, int max) {
        if (value == null
                || value.length() > max
                || value.indexOf(0) >= 0
                || value.codePoints().anyMatch(ch -> Character.getType(ch) == Character.SURROGATE))
            throw Fault.invalid("字段为空、含无效字符或超长");
        return value;
    }

    private static List<String> list(List<String> values, int max) {
        if (values == null) return List.of();
        if (values.size() > 32) throw Fault.invalid("列表超过 32 项");
        for (var item : values) required(item, max);
        return List.copyOf(values);
    }

    private static List<String> labels(List<String> values) {
        var result = list(values, 512);
        if (new HashSet<>(result).size() != result.size()) throw Fault.invalid("标注值不可重复");
        return result;
    }

    private static List<String> phrases(List<String> values) {
        var result = labels(values);
        if (RuleEvaluator.labels(result).size() != result.size()) throw Fault.invalid("归一化后短语重复");
        return result;
    }

    private static List<String> actions(List<String> values) {
        var result = list(values, 512);
        if (result.contains("-") && result.size() != 1) throw Fault.invalid("禁止触发的标记必须单独使用");
        return result;
    }
}
