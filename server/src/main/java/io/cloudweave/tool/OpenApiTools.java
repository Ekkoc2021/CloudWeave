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
        if (!schema.has("$ref")) return schema;
        String ref = schema.path("$ref").asText();
        if (schema.size() != 1
                || !ref.matches(
                        "#/(components/(schemas|parameters|requestBodies)|definitions|parameters)/[A-Za-z0-9._-]+"))
            throw Fault.invalid("只支持文档内直接引用");
        JsonNode actual = document.at(ref.substring(1));
        if (actual.isMissingNode() || actual.has("$ref")) throw Fault.invalid("引用不存在或存在多级间接引用");
        return actual;
    }

    private JsonNode shape(JsonNode raw, int depth) {
        var schema = resolve(raw);
        if (!schema.isObject() || depth > 6 || ++expanded > 128)
            throw Fault.invalid("结构无效、循环引用或过于复杂");
        var item = (ObjectNode) schema.deepCopy();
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
        var path = document.path("paths").path(op.path());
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
                    legacy.remove(List.of("in", "name", "required"));
                    type = legacy;
                }
                properties.set(name, shape(type, 0));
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
