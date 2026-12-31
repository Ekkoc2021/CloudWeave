package io.cloudweave.skill;

import io.cloudweave.governance.InferenceMeter;

import java.util.*;

/**
 * Only declared, adjacent, identical informational lines are redundant. Ordered actions are opaque.
 */
public final class SkillCompactor {
    private SkillCompactor() {}

    public record Result(String text, int original, int retained) {}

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
        return new Result(result, InferenceMeter.count(input), InferenceMeter.count(result));
    }
}
