package io.cloudweave.common;


import java.util.*;
import java.util.regex.Pattern;

public final class Terms {
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+|\\p{IsHan}+");

    private Terms() {}

    public static List<String> keywords(String text) {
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
}
