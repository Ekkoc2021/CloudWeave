package io.cloudweave.knowledge;

import io.cloudweave.common.UntrustedText;

import java.util.*;
import java.util.regex.Pattern;

/** Extract exactly one self-contained sentence. Never crop a negative, number or unit. */
final class HotSummary {
    private static final Pattern END = Pattern.compile("(?<=[。！？!?])|\\R");

    private HotSummary() {}

    static String extract(String content, int cap) {
        if (cap == 0 || !UntrustedText.eligible(content)) return null;
        String best = null;
        int score = -1;
        for (String raw : END.split(content)) {
            String sentence = raw.strip();
            int size = sentence.codePointCount(0, sentence.length());
            if (size < 6 || size > cap) continue;
            int weight = Math.min(60, size);
            if (sentence.codePoints().anyMatch(Character::isDigit)) weight += 60;
            if (List.of("禁止", "除外", "仅限", "不得", "不支持", "必须", "不可", "条件", "不允许").stream()
                    .anyMatch(sentence::contains)) weight += 160;
            if (weight > score) {
                score = weight;
                best = sentence;
            }
        }
        return best;
    }
}
