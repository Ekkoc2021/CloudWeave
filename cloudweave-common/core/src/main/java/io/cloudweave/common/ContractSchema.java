package io.cloudweave.common;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import java.util.*;

/**
 * Closed, bounded JSON Schema subset shared by applications, tools and imports. Reject unsupported
 * constraints rather than silently weakening a contract.
 */
public final class ContractSchema {
    private ContractSchema() {}

    private static final ObjectMapper JSON =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(32)
                                                    .maxNumberLength(64)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Set<String> COMMON = Set.of("type", "title", "description", "enum");
    private static final Map<String, Set<String>> KEYS =
            Map.of(
                    "object",
                    Set.of("properties", "additionalProperties", "required"),
                    "array",
                    Set.of("items", "minItems", "maxItems"),
                    "string",
                    Set.of("minLength", "maxLength"),
                    "integer",
                    Set.of("minimum", "maximum"),
                    "number",
                    Set.of("minimum", "maximum"),
                    "boolean",
                    Set.of());

    public static JsonNode parse(String body) {
        if (body == null || body.length() > 262144) throw Fault.invalid("JSON 长度超限");
        try {
            var node = JSON.readTree(body);
            if (node != null && !node.isMissingNode()) return node;
        } catch (JsonProcessingException ignored) {
        }
        throw Fault.invalid("JSON 格式错误、字段重复或嵌套过深");
    }

    public static void check(JsonNode schema) {
        if (schema == null
                || !schema.isObject()
                || !"object".equals(schema.path("type").asText())
                || schema.toString().length() > 16384)
            throw Fault.invalid("契约根节点须为 object，最多 16384 字符");
        check(schema, 0);
    }

    public static Set<String> names(JsonNode schema) {
        Set<String> names = new LinkedHashSet<>();
        schema.path("properties").fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static void check(JsonNode schema, int depth) {
        String type = schema.path("type").asText();
        if (depth > 6 || !KEYS.containsKey(type)) throw Fault.invalid("Schema 类型不支持或深度超过 6");
        schema.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!COMMON.contains(k) && !KEYS.get(type).contains(k))
                                throw Fault.invalid("不支持的 Schema 关键字 " + k);
                        });
        for (String k : List.of("title", "description"))
            if (schema.has(k)
                    && (!schema.get(k).isTextual() || schema.get(k).asText().length() > 512))
                throw Fault.invalid("Schema 说明格式错误");
        switch (type) {
            case "object" -> {
                var p = schema.path("properties");
                if (!p.isObject()
                        || p.size() > 32
                        || !BooleanNode.FALSE.equals(schema.get("additionalProperties")))
                    throw Fault.invalid("对象须定义 properties，最多 32 个字段，additionalProperties 须为 false");
                p.fields()
                        .forEachRemaining(
                                f -> {
                                    if (!f.getKey().matches("[A-Za-z][A-Za-z0-9_]{0,47}")
                                            || Set.of("constructor", "prototype")
                                                    .contains(f.getKey()))
                                        throw Fault.invalid("Schema 字段名无效");
                                    check(f.getValue(), depth + 1);
                                });
                if (schema.has("required")) {
                    var req = schema.get("required");
                    var seen = new HashSet<String>();
                    if (!req.isArray()) throw Fault.invalid("required 须为数组");
                    for (var k : req)
                        if (!k.isTextual() || !p.has(k.textValue()) || !seen.add(k.textValue()))
                            throw Fault.invalid("必填字段未知或重复");
                }
            }
            case "array" -> {
                bounds(schema, "minItems", "maxItems", 64);
                check(schema.path("items"), depth + 1);
            }
            case "string" -> bounds(schema, "minLength", "maxLength", 32768);
            case "integer", "number" -> {
                for (String k : List.of("minimum", "maximum"))
                    if (schema.has(k) && !schema.get(k).isNumber()) throw Fault.invalid("数值范围无效");
                if (schema.has("minimum")
                        && schema.has("maximum")
                        && schema.get("maximum")
                                        .decimalValue()
                                        .compareTo(schema.get("minimum").decimalValue())
                                < 0) throw Fault.invalid("数值上下限相反");
            }
        }
        if (schema.has("enum")) {
            var values = schema.get("enum");
            if (!values.isArray()
                    || values.isEmpty()
                    || values.size() > 64
                    || type.equals("object")
                    || type.equals("array")) throw Fault.invalid("仅支持 1–64 个标量枚举值");
            for (var v : values) validate(schema, v, "enum");
        }
    }

    private static void bounds(JsonNode s, String lo, String hi, int max) {
        for (String k : List.of(lo, hi))
            if (s.has(k)
                    && (!s.get(k).isIntegralNumber()
                            || !s.get(k).canConvertToInt()
                            || s.get(k).asInt() < 0
                            || s.get(k).asInt() > max)) throw Fault.invalid("Schema 长度范围错误");
        if (s.path(lo).asInt(0) > s.path(hi).asInt(max)) throw Fault.invalid("Schema 长度上下限相反");
    }

    public static void validate(JsonNode s, JsonNode v, String path) {
        boolean ok =
                switch (s.path("type").asText()) {
                    case "object" -> {
                        if (!v.isObject()) yield false;
                        for (var n : s.path("required"))
                            if (!v.has(n.textValue()))
                                throw Fault.invalid("缺少必填字段 " + path + "." + n.textValue());
                        v.fields()
                                .forEachRemaining(
                                        f -> {
                                            var child = s.path("properties").get(f.getKey());
                                            if (child == null)
                                                throw Fault.invalid(path + " 包含未声明字段");
                                            validate(child, f.getValue(), path + "." + f.getKey());
                                        });
                        yield true;
                    }
                    case "array" -> {
                        if (!v.isArray()
                                || v.size() < s.path("minItems").asInt(0)
                                || v.size() > s.path("maxItems").asInt(64)) yield false;
                        for (var item : v) validate(s.get("items"), item, path + "[]");
                        yield true;
                    }
                    case "string" -> {
                        if (!v.isTextual()) yield false;
                        String text = v.textValue();
                        int size = text.codePointCount(0, text.length());
                        yield size >= s.path("minLength").asInt(0)
                                && size <= s.path("maxLength").asInt(32768);
                    }
                    case "boolean" -> v.isBoolean();
                    case "integer", "number" ->
                            v.isNumber()
                                    && (!s.path("type").asText().equals("integer")
                                            || v.isIntegralNumber())
                                    && (!s.has("minimum")
                                            || v.decimalValue()
                                                            .compareTo(
                                                                    s.get("minimum").decimalValue())
                                                    >= 0)
                                    && (!s.has("maximum")
                                            || v.decimalValue()
                                                            .compareTo(
                                                                    s.get("maximum").decimalValue())
                                                    <= 0);
                    default -> false;
                };
        if (!ok
                || s.has("enum")
                        && !java.util.stream.StreamSupport.stream(
                                        s.get("enum").spliterator(), false)
                                .anyMatch(v::equals)) throw Fault.invalid(path + " 不符合字段类型、范围或枚举");
    }

    /** Keep the existing Map<String,String> wire contract, including queued and workflow inputs. */
    public static ObjectNode arguments(JsonNode s, Map<String, String> input, boolean project) {
        var result = JSON.createObjectNode();
        if (input != null)
            input.forEach(
                    (name, value) -> {
                        var field = s.path("properties").get(name);
                        if (field == null) {
                            if (!project) throw Fault.invalid("未声明的业务参数");
                            return;
                        }
                        if ("string".equals(field.path("type").asText())) result.put(name, value);
                        else result.set(name, parse(value));
                    });
        validate(s, result, "inputs");
        return result;
    }
}
