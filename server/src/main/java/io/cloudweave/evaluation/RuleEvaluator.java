package io.cloudweave.evaluation;

import io.cloudweave.evaluation.EvalModel.*;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Shared rules for normalized phrase labels, never for resource or tool identifiers. */
abstract class RuleEvaluator implements Evaluator {
    private static final Pattern SPACES = Pattern.compile("(?U)\\s+");
    private static final Pattern FORMATTING = Pattern.compile("\\p{Cf}+");

    static String normalize(String text) {
        if (text == null) return "";
        String clean = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return SPACES.matcher(FORMATTING.matcher(clean).replaceAll("")).replaceAll(" ").strip();
    }

    static List<String> labels(List<String> values) {
        return values.stream()
                .map(RuleEvaluator::normalize)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    static boolean completed(Trace t) {
        return "completed".equals(t.status()) && !normalize(t.answer()).isEmpty();
    }

    // A Chinese phrase can occur in a longer sentence. A code like WO-21 cannot match WO-210.
    static boolean contains(String text, String phrase) {
        if (phrase.isEmpty()) return false;
        for (int at = text.indexOf(phrase); at >= 0; at = text.indexOf(phrase, at + 1)) {
            int end = at + phrase.length();
            if (at > 0 && identifier(phrase.charAt(0)) && identifier(text.charAt(at - 1))) continue;
            if (end < text.length()
                    && identifier(phrase.charAt(phrase.length() - 1))
                    && identifier(text.charAt(end))) continue;
            return true;
        }
        return false;
    }

    private static boolean identifier(char c) {
        return c == '_' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9';
    }

    static Metric check(String key, boolean pass, String yes, String no) {
        return new Metric(key, pass ? 1d : 0d, pass ? yes : no);
    }

    static Metric ratio(String key, int hits, int total, String what) {
        if (total == 0) return missing(key, "缺少可评分标注");
        return new Metric(key, (double) hits / total, what + " " + hits + "/" + total);
    }

    static Metric missing(String key, String why) {
        return new Metric(key, null, why);
    }

    static List<Metric> unavailable(String why, String... keys) {
        return Arrays.stream(keys).map(k -> missing(k, why)).toList();
    }
}
