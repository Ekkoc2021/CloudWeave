package io.cloudweave.evaluation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.Trace;
import io.cloudweave.evaluation.OtlpTraceReader.Op;
import io.cloudweave.evaluation.OtlpTraceReader.Span;

import org.springframework.stereotype.Component;

import java.util.*;

@Component
public final class TelemetryModule implements EvaluationModule<TelemetryModule.Input> {
    public record Input(UUID suiteId, JsonNode otlp) {}

    record Step(
            int index,
            Integer parent,
            Op operation,
            String alias,
            boolean handoff,
            long offsetMs,
            long elapsedMs,
            int status,
            Boolean authorized) {}

    record Chain(
            int index,
            String caseId,
            long elapsedMs,
            int handoffs,
            int toolCalls,
            Long tokens,
            Long costNano,
            List<Step> steps,
            Set<String> gaps) {}

    record Capture(UUID suiteId, ExternalCapture external, List<Trace> traces) {}

    record Analysis(String source, List<Chain> chains, Capture replay) {}

    @Override
    public String kind() {
        return "TELEMETRY";
    }

    @Override
    public int phase() {
        return 43;
    }

    @Override
    public String title() {
        return "OpenTelemetry 调用链与外部回放";
    }

    @Override
    public String hint() {
        return "无需选择批次。填入脱敏 OTLP JSON 与目标题集 UUID。按示例补齐业务属性，复制 detail.replay 到外部回放，仅用于结果码题集。";
    }

    @Override
    public Class<Input> inputType() {
        return Input.class;
    }

    @Override
    public Input example() {
        // Genuine OTLP/JSON produced locally from four synthetic Java SDK 1.49.0 spans.
        try {
            return new Input(
                    UUID.fromString("00000000-0000-4000-8000-000000000043"),
                    new ObjectMapper()
                            .readTree(
                                    """
{"resourceSpans":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"unknown_service:java"}},
{"key":"telemetry.sdk.language","value":{"stringValue":"java"}},
{"key":"telemetry.sdk.name","value":{"stringValue":"opentelemetry"}},
{"key":"telemetry.sdk.version","value":{"stringValue":"1.49.0"}}]},"scopeSpans":[{"scope":{"name":"cw-synthetic",
"attributes":[]},
"spans":[
{"traceId":"2c74bfc5f46b0f33bc365a80585164a2","spanId":"668c9e080ab7f1ee","parentSpanId":"31ab95d96615ef4e","name":"execute_tool","kind":1,"startTimeUnixNano":"1750000000005000000","endTimeUnixNano":"1750000000014000000",
"attributes":[{"key":"gen_ai.operation.name","value":{"stringValue":"execute_tool"}},
{"key":"gen_ai.tool.name","value":{"stringValue":"tool-1"}},
{"key":"cw.authorized","value":{"boolValue":true}}],"events":[],"links":[],"status":{"code":1},"flags":257},
{"traceId":"2c74bfc5f46b0f33bc365a80585164a2","spanId":"c900665009c47c76","parentSpanId":"31ab95d96615ef4e","name":"chat","kind":1,"startTimeUnixNano":"1750000000015000000","endTimeUnixNano":"1750000000055000000",
"attributes":[{"key":"cw.cost_nano","value":{"intValue":"2000"}},
{"key":"gen_ai.usage.input_tokens","value":{"intValue":"75"}},
{"key":"gen_ai.usage.output_tokens","value":{"intValue":"25"}},
{"key":"gen_ai.operation.name","value":{"stringValue":"chat"}}],"events":[],"links":[],"status":{"code":1},"flags":257},
{"traceId":"2c74bfc5f46b0f33bc365a80585164a2","spanId":"31ab95d96615ef4e","parentSpanId":"ce1e20671221b2a8","name":"invoke_agent","kind":1,"startTimeUnixNano":"1750000000002000000","endTimeUnixNano":"1750000000056000000",
"attributes":[{"key":"gen_ai.operation.name","value":{"stringValue":"invoke_agent"}},
{"key":"gen_ai.agent.name","value":{"stringValue":"worker"}}],"events":[],"links":[],"status":{"code":1},"flags":257},
{"traceId":"2c74bfc5f46b0f33bc365a80585164a2","spanId":"ce1e20671221b2a8","name":"invoke_agent","kind":1,"startTimeUnixNano":"1750000000000000000","endTimeUnixNano":"1750000000060000000",
"attributes":[{"key":"cw.outcome","value":{"stringValue":"RESOLVED"}},
{"key":"gen_ai.operation.name","value":{"stringValue":"invoke_agent"}},
{"key":"gen_ai.agent.name","value":{"stringValue":"router"}},
{"key":"cw.complete","value":{"boolValue":true}},
{"key":"cw.case_id","value":{"stringValue":"case-1"}}],"events":[],"links":[],"status":{"code":1},"flags":257}]}]}]}
"""));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Override
    public Assessment assess(Input input, EvaluationContext context) {
        context.actor().manage();
        if (!context.jobs().isEmpty() || input == null || input.suiteId() == null)
            throw Fault.invalid("请提供目标题集标识与 OTLP 数据，无需选择评测任务");
        var groups = OtlpTraceReader.read(input.otlp());
        List<Chain> chains = new ArrayList<>();
        List<Trace> records = new ArrayList<>();
        Set<String> cases = new HashSet<>();
        int spans = 0, tools = 0, handoffs = 0;
        long maxMs = 0;
        for (var group : groups) {
            Chain chain = analyze(group, chains.size() + 1, records);
            if (chain.caseId() != null && !cases.add(chain.caseId()))
                throw Fault.invalid("多条调用链映射到同一题号");
            chains.add(chain);
            spans += chain.steps().size();
            tools += chain.toolCalls();
            handoffs += chain.handoffs();
            maxMs = Math.max(maxMs, chain.elapsedMs());
        }
        boolean complete = records.size() == chains.size();
        Capture replay =
                complete
                        ? new Capture(
                                input.suiteId(),
                                new ExternalCapture("cw-otlp", "v1", "HTTP_JSON", true, true),
                                List.copyOf(records))
                        : null;
        return new Assessment(
                complete,
                Map.of(
                        "traces",
                        (double) chains.size(),
                        "spans",
                        (double) spans,
                        "handoffs",
                        (double) handoffs,
                        "toolCalls",
                        (double) tools,
                        "maxLatencyMs",
                        (double) maxMs,
                        "evidenceCoverage",
                        records.size() / (double) chains.size()),
                List.of(
                        complete
                                ? "结构与证据齐全，仍需在外部回放入口校验题集和权限。"
                                : "存在错误、缺测或时序不明确，整批暂停导出。请核对每条链的 gaps。",
                        "调用关系和授权结果均来自外部自报。仅保留结果码与匿名拓扑，无法证明平台执行或回答质量。"),
                new Analysis("EXTERNAL_OTLP", List.copyOf(chains), replay));
    }

    private Chain analyze(Map<String, Span> spans, int index, List<Trace> records) {
        var roots = spans.values().stream().filter(s -> s.parent() == null).toList();
        if (roots.size() != 1) throw Fault.invalid("每条调用链必须恰好有一个根 span");
        Span root = roots.getFirst();
        var ordered =
                spans.values().stream()
                        .sorted(
                                Comparator.comparingLong(Span::start)
                                        .thenComparing(
                                                Comparator.comparingLong(Span::end).reversed())
                                        .thenComparing(Span::id))
                        .toList();
        Map<String, Integer> positions = new HashMap<>();
        for (int i = 0; i < ordered.size(); i++) positions.put(ordered.get(i).id(), i + 1);
        Set<String> gaps = new LinkedHashSet<>();
        if (root.op() != Op.AGENT || !Boolean.TRUE.equals(root.complete()))
            gaps.add("AGENT_ROOT_OR_CAPTURE_INCOMPLETE");
        if (root.caseId() == null || root.outcome() == null) gaps.add("CASE_OR_OUTCOME_UNMAPPED");
        List<Step> steps = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        Map<String, String> agents = new HashMap<>();
        int handoffs = 0;
        long lastToolEnd = 0, lastToolStart = -1;
        var usage = new Usage();
        for (var span : ordered) {
            var ancestor = inspectParents(span, spans, gaps);
            if (span.dropped()) gaps.add("DROPPED_DATA");
            if (span.status() == 2) gaps.add("SPAN_FAILED");
            if (span.status() == 0 && span.op() != Op.INFRA) gaps.add("STATUS_UNSET");
            if (span.op() == Op.UNSUPPORTED) gaps.add("UNKNOWN_OPERATION");
            if (Boolean.FALSE.equals(span.authorized())) gaps.add("PERMISSION_DENIED");
            String alias = null;
            boolean handoff = false;
            if (span.op() == Op.AGENT) {
                if (span.agent() == null) gaps.add("AGENT_NAME_MISSING");
                else {
                    alias = agents.computeIfAbsent(span.agent(), k -> "A" + (agents.size() + 1));
                    handoff =
                            ancestor != null
                                    && ancestor.agent() != null
                                    && !ancestor.agent().equals(span.agent());
                    if (handoff) handoffs++;
                }
            }
            if (span.op() == Op.TOOL) {
                alias = span.tool();
                if (alias == null) gaps.add("TOOL_ALIAS_UNMAPPED");
                if (span.authorized() == null) gaps.add("PERMISSION_MISSING");
                if (span.start() < lastToolEnd || span.start() == lastToolStart)
                    gaps.add("TOOL_ORDER_AMBIGUOUS");
                lastToolStart = span.start();
                lastToolEnd = Math.max(lastToolEnd, span.end());
                calls.add(alias);
                if (calls.size() > 32) gaps.add("TOO_MANY_TOOLS");
            }
            usage.collect(span, gaps);
            steps.add(
                    new Step(
                            positions.get(span.id()),
                            positions.get(span.parent()),
                            span.op(),
                            alias,
                            handoff,
                            Math.floorDiv(span.start() - root.start(), 1_000_000),
                            span.elapsedMs(),
                            span.status(),
                            span.authorized()));
        }
        if (gaps.contains("NESTED_MODEL_USAGE") || gaps.contains("USAGE_OUTSIDE_MODEL"))
            usage.ambiguous();
        if (usage.tokens() == null) gaps.add("TOKENS_UNKNOWN");
        if (usage.cost() == null) gaps.add("COST_UNKNOWN");
        if (gaps.isEmpty()) {
            records.add(
                    new Trace(
                            root.caseId(),
                            root.outcome(),
                            List.of(),
                            List.of(),
                            List.copyOf(calls),
                            null,
                            null,
                            "ABSTAIN".equals(root.outcome()),
                            root.elapsedMs(),
                            usage.tokens(),
                            usage.cost(),
                            "completed",
                            null));
        }
        return new Chain(
                index,
                root.caseId(),
                root.elapsedMs(),
                handoffs,
                calls.size(),
                usage.tokens(),
                usage.cost(),
                List.copyOf(steps),
                Collections.unmodifiableSet(gaps));
    }

    /**
     * Parent references are resolved within one trace. Check every component, including detached
     * cycles.
     */
    private static Span inspectParents(Span child, Map<String, Span> spans, Set<String> gaps) {
        Span agent = null;
        int depth = 0;
        for (var node = child; node.parent() != null; ) {
            if (++depth > 32) throw Fault.invalid("调用链包含循环或深度超过 32 条边");
            Span parent = spans.get(node.parent());
            if (parent == null) throw Fault.invalid("调用链缺少父 span，无法验证拓扑");
            if (node.start() < parent.start() || node.end() > parent.end())
                gaps.add("OUTSIDE_PARENT_WINDOW");
            if (agent == null && parent.op() == Op.AGENT) agent = parent;
            if (child.op() == Op.MODEL && parent.op() == Op.MODEL) gaps.add("NESTED_MODEL_USAGE");
            node = parent;
        }
        return agent;
    }

    /** Exactly one accounting level: generation spans. Never silently add parent aggregates. */
    private static final class Usage {
        private long tokens, cost;
        private boolean modelSeen, tokenGap, costGap;

        void collect(Span s, Set<String> gaps) {
            if (s.op() != Op.MODEL) {
                if (s.input() != null || s.output() != null || s.cost() != null)
                    gaps.add("USAGE_OUTSIDE_MODEL");
                return;
            }
            modelSeen = true;
            if (s.input() == null || s.output() == null) tokenGap = true;
            else tokens += s.input() + s.output();
            if (s.cost() == null) costGap = true;
            else cost += s.cost();
            if (tokens > 1_000_000_000L || cost > 9_000_000_000_000_000L)
                throw Fault.invalid("单链用量超过回放上限");
        }

        void ambiguous() {
            tokenGap = costGap = true;
        }

        Long tokens() {
            return !modelSeen || tokenGap ? null : tokens;
        }

        Long cost() {
            return !modelSeen || costGap ? null : cost;
        }
    }
}
