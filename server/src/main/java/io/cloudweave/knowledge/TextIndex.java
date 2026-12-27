package io.cloudweave.knowledge;

import io.cloudweave.common.Fault;

import java.util.*;
import java.util.regex.Pattern;

final class TextIndex {
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+|\\p{IsHan}+");

    private TextIndex() {}

    static List<String> keywords(String text) {
        var terms = new LinkedHashSet<String>();
        var words = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (words.find() && terms.size() < 512) {
            var word = words.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
                var chars = word.codePoints().toArray();
                if (chars.length == 1) terms.add(word);
                for (int i = 0; i < chars.length - 1 && terms.size() < 512; i++)
                    terms.add(new String(chars, i, 2));
            } else if (word.length() <= 64) terms.add(word);
        }
        return List.copyOf(terms);
    }

    static List<String> split(String input) {
        String body = input.strip().replace("\r\n", "\n");
        if (body.isEmpty() || body.length() > 16000) throw Fault.invalid("资料须为 1 至 16000 字符");
        var parts = new ArrayList<String>();
        while (!body.isEmpty()) {
            int end = Math.min(body.length(), 850);
            if (end < body.length()) {
                int boundary =
                        Math.max(body.lastIndexOf('\n', end - 1), body.lastIndexOf('。', end - 1));
                if (boundary >= 350) end = boundary + 1;
                if (Character.isHighSurrogate(body.charAt(end - 1))) end--;
            }
            parts.add(body.substring(0, end).strip());
            body = body.substring(end).strip();
        }
        return List.copyOf(parts);
    }
}
