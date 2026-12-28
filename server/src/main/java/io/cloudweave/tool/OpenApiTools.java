package io.cloudweave.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.common.*;
import io.cloudweave.tool.EnterpriseSettings.Operation;

import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.util.*;

/**
 * Pure local conversion. Only consider operations already registered by deployment. URLs,
 * authentication, examples and operation descriptions do not become executable settings.
 */
final class OpenApiTools {
    private final Json json;
    private final JsonNode document;
    private int expanded;

    OpenApiTools(String source, Json json) {
        this.json = json;
        if (source == null || source.length() > 262144) throw Fault.invalid("规范最多 256 Ki 字符");
        try {
            if (source.stripLeading().startsWith("{")) document = ContractSchema.parse(source);
            else {
                var options = new LoaderOptions();
                options.setAllowDuplicateKeys(false);
                options.setMaxAliasesForCollections(0);
                options.setNestingDepthLimit(24);
                options.setCodePointLimit(262144);
                Object data = new Yaml(new SafeConstructor(options)).load(source);
                document = json.mapper().valueToTree(data);
            }
        } catch (RuntimeException e) {
            throw Fault.invalid("请提供单份有效的 OpenAPI JSON 或 YAML");
        }
        if (document == null
                || !document.path("paths").isObject()
                || (!document.path("openapi").asText().matches("3\\.[01]\\.\\d+")
                        && !"2.0".equals(document.path("swagger").asText())))
            throw Fault.invalid("支持 OpenAPI 3.0/3.1 和 Swagger 2.0");
    }

    private JsonNode resolve(JsonNode schema) {
        var seen = new HashSet<String>();
        while (schema.has("$ref")) {
            String ref = schema.path("$ref").asText();
            if (schema.size() != 1
                    || !ref.matches(
                            "#/(components/(schemas|parameters|requestBodies|pathItems)|definitions|parameters)/[A-Za-z0-9._-]+"))
                throw Fault.invalid("仅支持文档内引用且引用不能包含附加约束");
            if (!seen.add(ref) || seen.size() > 12) throw Fault.invalid("文档内引用循环或链过长");
            schema = document.at(ref.substring(1));
            if (!schema.isObject()) throw Fault.invalid("本地引用不存在");
        }
        return schema;
    }

    /** Only flatten compatible object intersections. Never discard conflicting constraints. */
    private ObjectNode intersection(ObjectNode root, int depth) {
        var branches = root.remove("allOf");
        if (!branches.isArray() || branches.isEmpty() || branches.size() > 12 || depth > 6)
            throw Fault.invalid("allOf 组合层数或分支数量不合法");
        var result = json.mapper().createObjectNode().put("type", "object");
        ObjectNode fields = result.putObject("properties");
        var mandatory = new LinkedHashSet<String>();
        var closed = new ArrayList<Set<String>>();
        var parts = new ArrayList<JsonNode>();
        parts.add(root);
        branches.forEach(parts::add);
        for (var raw : parts) {
            if (++expanded > 128) throw Fault.invalid("组合结构过于复杂");
            var actual = resolve(raw);
            if (!actual.isObject()) throw Fault.invalid("allOf 仅支持对象");
            ObjectNode part = actual.deepCopy();
            if (part.has("allOf")) part = intersection(part, depth + 1);
            if (!"object".equals(part.path("type").asText("object"))
                    || part.has("properties") && !part.get("properties").isObject()
                    || part.has("required") && !part.get("required").isArray())
                throw Fault.invalid("allOf 仅支持对象");
            part.fieldNames()
                    .forEachRemaining(
                            key -> {
                                if (!Set.of(
                                                "properties",
                                                "required",
                                                "type",
                                                "title",
                                                "description",
                                                "additionalProperties",
                                                "example",
                                                "examples",
                                                "deprecated")
                                        .contains(key)) throw Fault.invalid("allOf 分支存在无法合并的约束");
                            });
            if (part.has("additionalProperties")) {
                if (!part.get("additionalProperties").isBoolean()
                        || part.get("additionalProperties").asBoolean())
                    throw Fault.invalid("集合禁止任意字段");
                closed.add(ContractSchema.names(part));
            }
            part.path("properties")
                    .fields()
                    .forEachRemaining(
                            f -> {
                                var old = fields.get(f.getKey());
                                if (old != null && !old.equals(f.getValue()))
                                    throw Fault.invalid("allOf 同名字段不兼容");
                                fields.set(f.getKey(), f.getValue());
                            });
            for (var r : part.path("required")) {
                if (!r.isTextual()) throw Fault.invalid("必填名称无效");
                mandatory.add(r.textValue());
            }
        }
        for (var keys : closed)
            if (!keys.containsAll(ContractSchema.names(result))) throw Fault.invalid("禁止扩展封闭分支");
        if (!closed.isEmpty()) result.put("additionalProperties", false);
        var required = result.putArray("required");
        mandatory.forEach(required::add);
        return result;
    }

    private JsonNode shape(JsonNode raw, int depth) {
        var schema = resolve(raw);
        if (!schema.isObject() || depth > 6 || ++expanded > 128)
            throw Fault.invalid("结构无效、循环引用或过于复杂");
        var item = (ObjectNode) schema.deepCopy();
        if (item.has("allOf")) item = intersection(item, 0);
        item.remove(List.of("example", "examples", "default", "deprecated", "externalDocs"));
        if (item.path("type").asText().equals("object")) {
            if (!item.has("additionalProperties")) item.put("additionalProperties", false);
            if (item.get("properties") instanceof ObjectNode properties) {
                var names = new ArrayList<String>();
                properties.fieldNames().forEachRemaining(names::add);
                for (String name : names)
                    properties.set(name, shape(properties.get(name), depth + 1));
            }
        }
        if (item.has("items")) item.set("items", shape(item.get("items"), depth + 1));
        if (item.toString().length() > 16384) throw Fault.invalid("展开后的 Schema 超限");
        return item;
    }

    JsonNode schema(Operation op) {
        var path = resolve(document.path("paths").path(op.path()));
        var operation = path.path(op.method().toLowerCase(Locale.ROOT));
        if (operation.isMissingNode()) return null;
        if (!operation.isObject() || path.has("$ref")) throw Fault.invalid("操作定义无效");
        expanded = 0;
        var result =
                json.mapper()
                        .createObjectNode()
                        .put("type", "object")
                        .put("additionalProperties", false);
        var properties = result.putObject("properties");
        var required = result.putArray("required");
        JsonNode body = null;
        if (operation.has("requestBody")) {
            var media =
                    resolve(operation.get("requestBody")).path("content").path("application/json");
            body = media.path("schema");
        }
        for (var part : List.of(path, operation)) {
            if (part.has("parameters") && !part.get("parameters").isArray())
                throw Fault.invalid("parameters 须为数组");
            for (var raw : part.path("parameters")) {
                var param = resolve(raw);
                String location = param.path("in").asText();
                String name = param.path("name").asText();
                if (location.equals("body") && body == null) {
                    body = param.path("schema");
                    continue;
                }
                if (!Set.of("path", "query").contains(location)
                        || properties.has(name)
                        || location.equals("path") != op.path().contains("{" + name + "}"))
                    throw Fault.invalid("路径或查询参数定义不匹配，禁止自定义请求头");
                JsonNode type = param.path("schema");
                if (type.isMissingNode()) {
                    var legacy = (ObjectNode) param.deepCopy();
                    legacy.remove(List.of("in", "name", "required", "collectionFormat"));
                    type = legacy;
                }
                if (param.has("content")
                        || param.path("allowReserved").asBoolean()
                        || param.has("style")
                                && !param.path("style")
                                        .asText()
                                        .equals(location.equals("path") ? "simple" : "form"))
                    throw Fault.invalid("不支持该参数序列化方式");
                var field = shape(type, 0);
                if (field.path("type").asText().equals("array")
                        && (!location.equals("query")
                                || !param.path("explode").asBoolean(true)
                                || document.has("swagger")
                                        && !"multi"
                                                .equals(param.path("collectionFormat").asText())))
                    throw Fault.invalid("数组仅支持重复查询键");
                properties.set(name, field);
                if (param.path("required").asBoolean() || location.equals("path"))
                    required.add(name);
            }
        }
        if (op.method().equals("POST")) {
            if (body == null || !properties.isEmpty())
                throw Fault.invalid("只读 POST 仅支持 JSON 对象请求体");
            return shape(body, 0);
        }
        if (body != null) throw Fault.invalid("GET 不支持请求体");
        return result;
    }
}
