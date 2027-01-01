package io.cloudweave.skill;


import java.util.*;

/**
 * Only declared, adjacent, identical informational lines are redundant. Ordered actions are opaque.
 */
@org.springframework.stereotype.Component
public final class SkillCompactor implements Compaction {
    private SkillCompactor() {}

    public Result preview(String text) { return apply(text); }

    public static Result apply(String input) {
        String previous = null;
        var lines = new ArrayList<String>();
        boolean fenced = false;
        for (String line : input.split("\n", -1)) {
            if (line.stripLeading().startsWith("```") || line.stripLeading().startsWith("~~~"))
                fenced = !fenced;
            if (!fenced
                    && line.equals(previous)
                    && (line.startsWith("说明：") || line.startsWith("背景：") || line.startsWith("参考：")))
                continue;
            lines.add(line);
            previous = line;
        }
        String result = String.join("\n", lines);
        return new Result(result, io.cloudweave.model.TokenCount.count(input), io.cloudweave.model.TokenCount.count(result));
    }
}
