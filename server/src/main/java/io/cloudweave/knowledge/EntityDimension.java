package io.cloudweave.knowledge;

import io.cloudweave.common.Fault;

import java.util.*;
import java.util.regex.Pattern;

/** Versioned dictionary of mutually exclusive business entities, not an authorization grant. */
public record EntityDimension(
        String name, boolean required, List<String> triggers, List<List<String>> values) {
    private static final Pattern LITERAL = Pattern.compile("[\\p{L}\\p{N}._+ -]+");
    private static final int UNKNOWN = -1, AMBIGUOUS = -2;

    public EntityDimension {
        name = literal(name);
        if (values == null || values.isEmpty() || values.size() > 64)
            throw Fault.invalid("每个实体维度需配置 1–64 个实体");
        if (required && triggers != null && !triggers.isEmpty())
            throw Fault.invalid("实体已设为必填，不需要额外触发词");
        triggers =
                triggers == null || triggers.isEmpty()
                        ? List.of()
                        : validated(triggers, new HashSet<>());
        Set<String> seen = new HashSet<>();
        var validated = new ArrayList<List<String>>();
        for (var aliases : values) validated.add(validated(aliases, seen));
        values = List.copyOf(validated);
    }

    private static List<String> validated(List<String> group, Set<String> seen) {
        if (group == null || group.isEmpty() || group.size() > 8)
            throw Fault.invalid("每组填写 1–8 个不同词项");
        List<String> copy = new ArrayList<>();
        for (String raw : group) {
            String value = literal(raw);
            if (!seen.add(value)) throw Fault.invalid("同一维度不能重复使用实体名称或别名");
            copy.add(value);
        }
        return List.copyOf(copy);
    }

    private static String literal(String input) {
        if (input == null || input.length() > 48) throw Fault.invalid("实体名称或词项无效");
        String value = EvidencePolicy.normalize(input.strip());
        if (value.length() < 2
                || value.length() > 48
                || !LITERAL.matcher(value).matches()
                || !value.codePoints().anyMatch(Character::isLetterOrDigit))
            throw Fault.invalid("名称、触发词和实体别名应含字母或数字，长度 2–48");
        return value;
    }

    // Matching is conservative. A paragraph mentioning two stores cannot bind a time to one.
    private int resolve(String text) {
        int found = UNKNOWN;
        for (int i = 0; i < values.size(); i++) {
            for (String alias : values.get(i)) {
                if (!EvidenceGate.contains(text, alias)) continue;
                if (found != UNKNOWN) return AMBIGUOUS;
                found = i;
                break;
            }
        }
        return found;
    }

    Optional<Binding> bind(String normalizedQuery) {
        int id = resolve(normalizedQuery);
        if (id == UNKNOWN
                && !required
                && triggers.stream().noneMatch(t -> EvidenceGate.contains(normalizedQuery, t)))
            return Optional.empty();
        return Optional.of(new Binding(this, id));
    }

    record Binding(EntityDimension dimension, int expected) {
        EvidenceGate.Reason check(String body) {
            if (expected == UNKNOWN) return EvidenceGate.Reason.UNKNOWN_ENTITY;
            if (expected == AMBIGUOUS) return EvidenceGate.Reason.AMBIGUOUS_ENTITY;
            int actual = dimension.resolve(body);
            if (actual == AMBIGUOUS) return EvidenceGate.Reason.AMBIGUOUS_ENTITY;
            return actual == expected
                    ? EvidenceGate.Reason.ACCEPT
                    : EvidenceGate.Reason.ENTITY_MISMATCH;
        }
    }
}
