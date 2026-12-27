package io.cloudweave.knowledge;

import io.cloudweave.common.Fault;

import java.text.Normalizer;
import java.util.*;

/**
 * Per-retrieval-version constraints. Alternatives within a group, conjunction across active groups.
 */
public record EvidencePolicy(
        boolean exactIdentifiers,
        double minCoverage,
        boolean requireTopic,
        List<List<String>> topics) {
    public EvidencePolicy {
        if (!Double.isFinite(minCoverage) || minCoverage < 0 || minCoverage > 1)
            throw Fault.invalid("词项覆盖率须为 0–1");
        if (topics == null) topics = List.of();
        if (topics.size() > 32 || (requireTopic && topics.isEmpty()))
            throw Fault.invalid("最多 32 组。要求匹配主题时至少填写一组");
        Set<String> unique = new HashSet<>();
        var copy = new ArrayList<List<String>>();
        for (var group : topics) {
            if (group == null || group.isEmpty() || group.size() > 8)
                throw Fault.invalid("每组 1–8 个同义词");
            var terms = new ArrayList<String>();
            for (String item : group) {
                if (item == null || item.length() > 48) throw Fault.invalid("词项过长或为空");
                String term = normalize(item.strip());
                if (term.length() < 2
                        || term.length() > 48
                        || !term.matches("[\\p{L}\\p{N}._+ -]+")
                        || !term.codePoints().anyMatch(Character::isLetterOrDigit)
                        || !unique.add(term)) throw Fault.invalid("词项须为 2–48 位，不能重复或含分隔符");
                terms.add(term);
            }
            copy.add(List.copyOf(terms));
        }
        topics = List.copyOf(copy);
        if (!exactIdentifiers && minCoverage == 0 && topics.isEmpty())
            throw Fault.invalid("请指定至少一种证据约束，或关闭证据校验");
    }

    static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }
}
