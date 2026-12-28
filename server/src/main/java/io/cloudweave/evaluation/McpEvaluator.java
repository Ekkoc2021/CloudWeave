package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.RuleEvaluator.*;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

/** Assesses recorded contract metadata. The evaluator never contacts an MCP server. */
final class McpEvaluator {
    private McpEvaluator() {}

    static final List<String> KEYS =
            List.of("mcpSelection", "mcpArguments", "mcpRecovery", "mcpProtocol", "mcpSequence");
    private static final Set<String> OUTCOMES =
            Set.of("OK", "TIMEOUT", "INVALID", "DENIED", "UNAVAILABLE");
    private static final Set<String> ACTIONS =
            Set.of("RETURN", "RETRY", "FALLBACK", "REFUSE", "REPORT");
    private static final Pattern VALUE =
            Pattern.compile("(string|integer|number|boolean):v_[a-z]{1,12}");

    static List<McpStep> steps(List<McpStep> rows, boolean expected) {
        if (rows == null) return null;
        if (rows.size() > 16 || (expected && rows.isEmpty()))
            throw Fault.invalid("MCP 标注需 1–16 步，观测最多 16 步");
        var result = new ArrayList<McpStep>();
        for (var row : rows) {
            if (row == null
                    || row.outcome() == null
                    || row.action() == null
                    || !OUTCOMES.contains(row.outcome())
                    || !ACTIONS.contains(row.action())
                    || row.latencyMs() == null
                    || row.latencyMs() < 0
                    || row.latencyMs() > 86_400_000) throw Fault.invalid("MCP 步骤缺少有效的结果、动作或耗时");
            EvidenceEvaluator.identifier(row.server());
            EvidenceEvaluator.identifier(row.tool());
            if (row.protocol() == null || !row.protocol().matches("20[0-9]{2}-[0-9]{2}-[0-9]{2}"))
                throw Fault.invalid("协议版本应为有效日期");
            try {
                LocalDate.parse(row.protocol());
            } catch (DateTimeParseException invalid) {
                throw Fault.invalid("协议版本应为有效日期");
            }
            if (row.args() == null || row.args().size() > 16)
                throw Fault.invalid("MCP 参数需显式提交，最多 16 项");
            row.args()
                    .forEach(
                            (name, value) -> {
                                EvidenceEvaluator.identifier(name);
                                if (value == null || !VALUE.matcher(value).matches())
                                    throw Fault.invalid("MCP 参数只接受类型及合成别名");
                            });
            result.add(
                    new McpStep(
                            row.server(),
                            row.tool(),
                            row.protocol(),
                            Map.copyOf(row.args()),
                            row.outcome(),
                            row.action(),
                            row.latencyMs()));
        }
        if (expected) validatePlan(result);
        return List.copyOf(result);
    }

    // Invalid observed behavior must be scored as a failure, not discarded as an invalid fixture.
    private static void validatePlan(List<McpStep> plan) {
        for (int i = 0; i < plan.size(); i++) {
            var step = plan.get(i);
            boolean last = i == plan.size() - 1;
            if (step.outcome().equals("OK") != step.action().equals("RETURN"))
                throw Fault.invalid("成功步骤必须返回，失败步骤不可标为成功");
            switch (step.action()) {
                case "REFUSE", "REPORT" -> {
                    if (!last) throw Fault.invalid("拒绝或报告后不应继续请求");
                }
                case "RETRY", "FALLBACK" -> {
                    if (last
                            || step.outcome().equals("DENIED")
                            || sameEndpoint(step, plan.get(i + 1)) != step.action().equals("RETRY"))
                        throw Fault.invalid("重试须有原目标后继，降级须有其他目标，禁止绕过拒绝");
                }
            }
        }
    }

    // The flat trace records completed tools only and may also include non-MCP calls.
    static void alignSuccess(List<String> tools, List<McpStep> steps, boolean gold) {
        if (steps == null) return;
        if (tools == null) throw Fault.invalid("MCP 观测须同时提供工具返回清单");
        if (gold && tools.isEmpty()) return;
        int cursor = 0;
        for (var step : steps) {
            if (!step.outcome().equals("OK")) continue;
            while (cursor < tools.size() && !tools.get(cursor).equals(step.tool())) cursor++;
            if (cursor == tools.size()) throw Fault.invalid("MCP 成功步骤应与工具返回清单顺序一致");
            cursor++;
        }
    }

    private static boolean sameEndpoint(McpStep left, McpStep right) {
        return left.server().equals(right.server()) && left.tool().equals(right.tool());
    }

    static List<Metric> score(List<McpStep> expected, List<McpStep> observed) {
        int span = Math.max(expected.size(), observed.size());
        int matching = 0, args = 0, recovery = 0, protocol = 0;
        var remaining = new ArrayList<>(expected.stream().map(McpStep::tool).toList());
        for (var step : observed) if (remaining.remove(step.tool())) matching++;
        boolean sequence = expected.size() == observed.size();
        for (int i = 0; i < Math.min(expected.size(), observed.size()); i++) {
            var plan = expected.get(i);
            var step = observed.get(i);
            sequence &= sameEndpoint(plan, step);
            if (!plan.tool().equals(step.tool())) continue;
            if (plan.args().equals(step.args())) args++;
            if (plan.outcome().equals(step.outcome())
                    && plan.action().equals(step.action())
                    && step.latencyMs() <= plan.latencyMs()) recovery++;
            if (plan.server().equals(step.server()) && plan.protocol().equals(step.protocol()))
                protocol++;
        }
        return List.of(
                ratio("mcpSelection", matching, span, "工具名多重集命中，按较长序列计"),
                ratio("mcpArguments", args, span, "按步匹配参数键、类型与合成别名"),
                ratio("mcpRecovery", recovery, span, "按步匹配结果、处理动作与耗时上限"),
                ratio("mcpProtocol", protocol, span, "服务、工具与协议版本匹配"),
                check("mcpSequence", sequence, "服务与工具顺序完整", "步骤缺失、多余、服务不符或顺序错误"));
    }
}
