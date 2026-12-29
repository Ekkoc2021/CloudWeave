package io.cloudweave.evaluation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;

import io.cloudweave.common.Fault;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.*;

/** Only server-side plug-ins can contribute system instructions. */
@Component
public final class ProbeRegistry {
    private static final ObjectMapper REPLY =
            new ObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Map<String, ProbeDefinition<?>> byKind = new TreeMap<>();

    record Module(String kind, String title, String hint, Object example) {}

    ProbeRegistry(List<ProbeDefinition<?>> entries) {
        for (var def : entries) {
            if (!def.kind().matches("[A-Z_]{1,48}") || byKind.put(def.kind(), def) != null)
                throw new IllegalStateException("研判模块标识无效或重复");
        }
    }

    ProbeDefinition<?> get(String kind) {
        if (kind == null || !byKind.containsKey(kind)) throw Fault.invalid("请选择可用研判类型");
        return byKind.get(kind);
    }

    List<Module> modules() {
        return byKind.values().stream()
                .map(d -> new Module(d.kind(), d.title(), d.hint(), d.example()))
                .toList();
    }

    public String system(String kind) {
        return "CW_PROBE_" + get(kind).kind() + "\n" + get(kind).system();
    }

    static JsonNode parse(String text) {
        if (text != null && text.length() <= 16000) {
            try {
                JsonNode node = REPLY.readTree(text);
                if (node != null && node.isObject()) return node;
            } catch (IOException ignored) {
                // Never reflect model data or parser excerpts to callers.
            }
        }
        throw Fault.invalid("模型输出不符合研判契约");
    }
}
