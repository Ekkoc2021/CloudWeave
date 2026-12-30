package io.cloudweave.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import java.util.*;

/** Additional objects use named dimensions, so e.g. region 17 never grants account 17. */
final class JointAccess {
    private JointAccess() {}

    private static final String KEY = "cwJoint";

    static JsonNode pin(JsonNode contract, Map<String, String> rules, Json json) {
        if (contract.has(KEY)) throw Fault.invalid("保留字段冲突");
        if (rules.isEmpty()) return contract;
        for (String path : rules.values()) {
            var current = contract.path("inputSchema");
            for (String part : parts(path)) {
                if (part.equals("*") && current.path("type").asText().equals("array")) {
                    current = current.path("items");
                } else {
                    boolean required = false;
                    for (var name : current.path("required"))
                        if (part.equals(name.asText())) required = true;
                    if (!required) throw Fault.invalid("联合授权路径必须逐层必填");
                    current = current.path("properties").path(part);
                }
            }
            if (!current.path("type").asText().equals("string")) throw Fault.invalid("联合授权字段须为字符串");
        }
        ObjectNode copy = contract.deepCopy();
        copy.set(KEY, json.mapper().valueToTree(rules));
        return copy;
    }

    static JsonNode remote(JsonNode contract) {
        if (!contract.has(KEY)) return contract;
        ObjectNode copy = contract.deepCopy();
        copy.remove(KEY);
        return copy;
    }

    static boolean allows(Actor actor, String tool, JsonNode contract, JsonNode input) {
        if (contract == null || !contract.has(KEY)) return true;
        var rules = contract.get(KEY).fields();
        while (rules.hasNext()) {
            var rule = rules.next();
            if (!check(actor, tool, rule.getKey(), input, parts(rule.getValue().asText()), 0))
                return false;
        }
        return true;
    }

    /** Explain every pinned dimension without echoing submitted object values. */
    static Map<String, Boolean> dimensions(Actor actor, String tool, JsonNode contract, JsonNode input) {
        if (contract == null || !contract.has(KEY)) return Map.of();
        var result = new TreeMap<String, Boolean>();
        contract.get(KEY).fields().forEachRemaining(rule -> {
            String path = rule.getValue().asText();
            result.put(rule.getKey() + " " + path, check(actor, tool, rule.getKey(), input, parts(path), 0));
        });
        return result;
    }

    private static String[] parts(String path) {
        return path.substring(1).split("/");
    }

    private static boolean check(
            Actor actor, String tool, String dimension, JsonNode node, String[] path, int i) {
        if (i == path.length) {
            String value = node.textValue();
            return Rights.validValue(value)
                    && (actor.role() == MemberProfile.Role.OWNER
                            || actor.rights()
                                    .objects()
                                    .contains(tool + "/" + dimension + ":" + value));
        }
        if (!path[i].equals("*"))
            return check(actor, tool, dimension, node.path(path[i]), path, i + 1);
        if (!node.isArray() || node.isEmpty()) return false;
        for (var item : node) if (!check(actor, tool, dimension, item, path, i + 1)) return false;
        return true;
    }
}
