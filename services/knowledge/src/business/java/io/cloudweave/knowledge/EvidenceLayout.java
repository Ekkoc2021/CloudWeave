package io.cloudweave.knowledge;

import io.cloudweave.knowledge.KnowledgePort.Source;

import java.util.*;

/**
 * Keep the strongest evidence at the start, the runner-up at the end, and shorten only the middle.
 */
final class EvidenceLayout {
    private EvidenceLayout() {}

    static List<Source> place(List<Source> ranked, RetrievalProfile plan, String question) {
        var result = new ArrayList<>(ranked);
        if (plan.headTail() && result.size() > 2) result.add(result.remove(1));
        if (plan.summaryChars() > 0) {
            var terms = TextIndex.keywords(question);
            for (int i = 1; i < result.size() - 1; i++) {
                var s = result.get(i);
                result.set(
                        i,
                        new Source(
                                s.sourceId(),
                                s.title(),
                                s.locator(),
                                s.indexVersion(),
                                extract(s.excerpt(), terms, plan.summaryChars()),
                                s.kb(),
                                s.documentKey()));
            }
        }
        return List.copyOf(result);
    }

    // Citation still identifies the full permission-checked source, never a second copy.
    static String forPrompt(
            String text, String query, io.cloudweave.production.LaunchPolicy.Evidence limits) {
        if (text.length() <= limits.overflowChars()) return text;
        return "【证据节选】" + extract(text, TextIndex.keywords(query), limits.summaryChars());
    }

    static String extract(String text, List<String> terms, int budget) {
        if (text.length() <= budget) return text;
        int best = -1, from = 0;
        for (int i = 0; i < text.length(); i += Math.max(1, budget / 2)) {
            String part =
                    text.substring(i, Math.min(text.length(), i + budget - 1))
                            .toLowerCase(Locale.ROOT);
            int score = (int) terms.stream().filter(part::contains).count();
            if (score > best) {
                best = score;
                from = i;
            }
        }
        if (Character.isLowSurrogate(text.charAt(from))) from++;
        int end = Math.min(text.length(), from + budget - 1);
        if (end > from && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return (from > 0 ? "…" : "") + text.substring(from, end) + (from == 0 ? "…" : "");
    }
}
