package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;

import jakarta.validation.constraints.*;

import java.util.*;
import java.util.stream.Collectors;

/** Grant exact resources. The two sides of a slash are never wildcard patterns. */
public record Rights(
        @NotNull @Size(max = 256) Set<@NotBlank String> agents,
        @NotNull @Size(max = 500) Set<@NotBlank String> documents,
        @NotNull @Size(max = 500) Set<@NotBlank String> objects) {
    public Rights {
        agents = immutable(agents);
        documents = immutable(documents);
        objects = immutable(objects);
    }

    private static Set<String> immutable(Set<String> values) {
        return values == null ? null : Set.copyOf(values);
    }

    public Set<String> libraries() {
        return documents.stream()
                .map(k -> k.substring(0, k.indexOf('/')))
                .collect(Collectors.toUnmodifiableSet());
    }

    public void check() {
        agents.forEach(Json::key);
        for (String doc : documents) {
            var parts = pair(doc);
            Json.key(parts[0]);
            Json.key(parts[1]);
        }
        for (String grant : objects) {
            if (grant.equals("current_date")) continue;
            var parts = pair(grant);
            if (!parts[0].matches("[a-z][a-z0-9_-]{0,63}")
                    || Set.of("current_date", "load_skill", "search_tools").contains(parts[0])
                    || !(validValue(parts[1])
                            || parts[1].matches("[a-z][a-z0-9_]{0,31}:[a-zA-Z0-9._-]{1,128}")))
                throw Fault.invalid("请使用工具名/对象标识或工具名/维度:对象标识");
        }
    }

    public static boolean validValue(String value) {
        return value != null && value.matches("[a-zA-Z0-9._-]{1,128}");
    }

    private static String[] pair(String s) {
        var parts = s.split("/", -1);
        if (parts.length != 2) throw Fault.invalid("请填写知识库/文档或工具/对象");
        return parts;
    }

    public boolean covers(Rights child) {
        return agents.containsAll(child.agents)
                && documents.containsAll(child.documents)
                && objects.containsAll(child.objects);
    }
}
