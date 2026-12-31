package io.cloudweave.evaluation;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.Fault;

import java.util.*;
import java.util.regex.Pattern;

/** Batch reader for OTLP/JSON. Raw IDs and agent names never cross the assessment boundary. */
final class OtlpTraceReader {
    private static final int MAX_SPANS = 256;
    private static final Pattern HEX = Pattern.compile("[0-9A-Fa-f]+");
    private static final Pattern UINT = Pattern.compile("[0-9]{1,19}");
    private static final Pattern CASE = Pattern.compile("case-[1-9][0-9]{0,2}");
    private static final Pattern TOOL = Pattern.compile("tool-[1-9][0-9]{0,2}");
    private static final Set<String> ANSWERS = Set.of("RESOLVED", "PENDING", "ABSTAIN", "UNKNOWN");
    private static final Set<String> KEYS =
            Set.of(
                    "gen_ai.operation.name",
                    "gen_ai.tool.name",
                    "gen_ai.agent.name",
                    "gen_ai.usage.input_tokens",
                    "gen_ai.usage.output_tokens",
                    "cw.case_id",
                    "cw.outcome",
                    "cw.complete",
                    "cw.cost_nano",
                    "cw.authorized");

    enum Op {
        AGENT,
        TOOL,
        MODEL,
        INFRA,
        UNSUPPORTED
    }

    record Span(
            String id,
            String parent,
            long start,
            long end,
            int status,
            boolean dropped,
            Op op,
            String agent,
            String tool,
            String caseId,
            String outcome,
            Boolean complete,
            Boolean authorized,
            Long input,
            Long output,
            Long cost) {
        long elapsedMs() {
            return Math.ceilDiv(end - start, 1_000_000);
        }
    }

    private OtlpTraceReader() {}

    static Collection<Map<String, Span>> read(JsonNode document) {
        Map<String, Map<String, Span>> traces = new LinkedHashMap<>();
        int count = 0;
        for (var resource : array(document, "resourceSpans", 64)) {
            for (var scope : array(resource, "scopeSpans", 64)) {
                for (var span : array(scope, "spans", MAX_SPANS)) {
                    if (++count > MAX_SPANS) throw Fault.invalid("一批最多导入 256 个 span");
                    var traceId = id(span.path("traceId"), 32);
                    var group = traces.computeIfAbsent(traceId, unused -> new LinkedHashMap<>());
                    if (traces.size() > 100) throw Fault.invalid("最多允许 100 条调用链");
                    var parsed = readSpan(span);
                    if (group.putIfAbsent(parsed.id(), parsed) != null)
                        throw Fault.invalid("同一条调用链出现重复 spanId");
                }
            }
        }
        return traces.values();
    }

    private static JsonNode array(JsonNode obj, String key, int bound) {
        if (obj == null
                || !obj.path(key).isArray()
                || obj.path(key).isEmpty()
                || obj.path(key).size() > bound)
            throw Fault.invalid("OTLP 缺少有效的 " + key + " 数组，或超出单层上限");
        return obj.path(key);
    }

    private static String id(JsonNode node, int length) {
        String value = node.textValue();
        if (value == null
                || value.length() != length
                || !HEX.matcher(value).matches()
                || value.equals("0".repeat(length)))
            throw Fault.invalid("traceId 或 spanId 应为非零定长十六进制标识");
        return value.toLowerCase(Locale.ROOT);
    }

    private static Span readSpan(JsonNode s) {
        var id = id(s.path("spanId"), 16);
        var parent = s.path("parentSpanId");
        var parentId =
                parent.isMissingNode() || "".equals(parent.textValue()) ? null : id(parent, 16);
        var start = unsigned(s.path("startTimeUnixNano"));
        var end = unsigned(s.path("endTimeUnixNano"));
        if (start < 1 || end < start || end - start > 86_400_000_000_000L)
            throw Fault.invalid("调用起止时刻无效或耗时超过一天");
        var status = s.path("status");
        if (!status.isMissingNode() && !status.isObject())
            throw Fault.invalid("status 必须是 OTLP 对象");
        var code = status.path("code");
        if (!code.isMissingNode()
                && (!code.isIntegralNumber()
                        || !code.canConvertToInt()
                        || code.intValue() < 0
                        || code.intValue() > 2))
            throw Fault.invalid("OTLP status.code 必须是 0、1 或 2");
        boolean dropped = false;
        for (String field :
                List.of("droppedAttributesCount", "droppedEventsCount", "droppedLinksCount")) {
            if (s.has(field) && unsigned(s.get(field)) > 0) dropped = true;
        }
        var attrs = Attributes.parse(s.path("attributes"));
        var operation = attrs.text("gen_ai.operation.name");
        var op =
                operation == null
                        ? Op.INFRA
                        : switch (operation) {
                            case "invoke_agent" -> Op.AGENT;
                            case "execute_tool" -> Op.TOOL;
                            case "chat", "generate_content", "text_completion" -> Op.MODEL;
                            case "retrieval" -> Op.INFRA;
                            default -> Op.UNSUPPORTED;
                        };
        var tool = attrs.text("gen_ai.tool.name");
        var question = attrs.text("cw.case_id");
        var answer = attrs.text("cw.outcome");
        return new Span(
                id,
                parentId,
                start,
                end,
                code.intValue(),
                dropped,
                op,
                attrs.text("gen_ai.agent.name"),
                tool != null && TOOL.matcher(tool).matches() ? tool : null,
                question != null && CASE.matcher(question).matches() ? question : null,
                answer != null && ANSWERS.contains(answer) ? answer : null,
                attrs.flag("cw.complete"),
                attrs.flag("cw.authorized"),
                attrs.number("gen_ai.usage.input_tokens", 1_000_000_000L),
                attrs.number("gen_ai.usage.output_tokens", 1_000_000_000L),
                attrs.number("cw.cost_nano", 9_000_000_000_000_000L));
    }

    private static long unsigned(JsonNode n) {
        if (n.isIntegralNumber() && n.canConvertToLong() && n.longValue() >= 0)
            return n.longValue();
        if (n.isTextual() && UINT.matcher(n.textValue()).matches()) {
            try {
                return Long.parseLong(n.textValue());
            } catch (NumberFormatException ex) {
                throw Fault.invalid("OTLP 数值超出范围");
            }
        }
        throw Fault.invalid("OTLP 数值应是非负整数或十进制整数字符串");
    }

    private record Attributes(Map<String, JsonNode> values) {
        static Attributes parse(JsonNode attrs) {
            if (attrs.isMissingNode()) return new Attributes(Map.of());
            if (!attrs.isArray() || attrs.size() > 128) throw Fault.invalid("每个 span 的属性上限是 128 个");
            Map<String, JsonNode> map = new HashMap<>();
            for (var item : attrs) {
                String key = item.path("key").textValue();
                if (key == null || key.isBlank() || key.length() > 256)
                    throw Fault.invalid("OTLP 属性名无效");
                if (!KEYS.contains(key)) continue;
                var value = item.path("value");
                if (!value.isObject() || value.size() != 1 || map.putIfAbsent(key, value) != null)
                    throw Fault.invalid("关键属性重复或 AnyValue 不符合单值约束");
            }
            return new Attributes(map);
        }

        String text(String key) {
            if (!values.containsKey(key)) return null;
            var s = values.get(key).path("stringValue").textValue();
            if (s == null || s.isBlank() || s.length() > 256)
                throw Fault.invalid("关键属性需要 1–256 位非空 stringValue");
            return s;
        }

        Boolean flag(String key) {
            if (!values.containsKey(key)) return null;
            var b = values.get(key).path("boolValue");
            if (!b.isBoolean()) throw Fault.invalid("关键属性需要 boolValue");
            return b.booleanValue();
        }

        Long number(String key, long bound) {
            if (!values.containsKey(key)) return null;
            long n = unsigned(values.get(key).path("intValue"));
            if (n > bound) throw Fault.invalid("单步用量超出平台支持范围");
            return n;
        }
    }
}
