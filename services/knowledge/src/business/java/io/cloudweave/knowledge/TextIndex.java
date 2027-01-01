package io.cloudweave.knowledge;

import io.cloudweave.common.Fault;

import java.util.*;
import java.util.regex.Pattern;

public final class TextIndex {
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+|\\p{IsHan}+");

    private TextIndex() {}

    public static List<String> keywords(String text) { return io.cloudweave.common.Terms.keywords(text); }

    static List<String> split(String input) {
        return split(input, 850, 0);
    }

    static List<String> split(String input, int size, int overlap) {
        if (size < 200 || size > 1600 || overlap < 0 || overlap > size / 4)
            throw Fault.invalid("段长 200–1600，重叠不得超过段长的四分之一");
        String body = input.strip().replace("\r\n", "\n");
        if (body.isEmpty() || body.length() > 16000) throw Fault.invalid("资料须为 1 至 16000 字符");
        var parts = new ArrayList<String>();
        while (!body.isEmpty()) {
            int end = Math.min(body.length(), size);
            if (end < body.length()) {
                int boundary =
                        Math.max(body.lastIndexOf('\n', end - 1), body.lastIndexOf('。', end - 1));
                if (boundary >= size * 7 / 17) end = boundary + 1;
                if (Character.isHighSurrogate(body.charAt(end - 1))) end--;
            }
            parts.add(body.substring(0, end).strip());
            if (parts.size() > 100) throw Fault.invalid("切片超过 100 段，请增加段长或拆分资料");
            if (end == body.length()) break;
            int next = end - overlap;
            if (Character.isLowSurrogate(body.charAt(next))) next++;
            body = body.substring(next).strip();
        }
        return List.copyOf(parts);
    }
}
