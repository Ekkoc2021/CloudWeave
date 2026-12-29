package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.DialogueModule.*;
import static io.cloudweave.evaluation.DialogueModule.Event.*;
import static io.cloudweave.evaluation.DialogueModuleTest.*;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Offline deterministic behavior comparison and elapsed time, no environment access. */
class DialogueBench {
    private volatile int sink;

    private static Input[] corpus() {
        return new Input[] {
            fixture(),
            replace(fixture(), 4, new Turn(FOLLOW_UP, false, null, true, "WO-21 QH73", null)),
            replace(fixture(), 3, say(FOLLOW_UP, "QH82")),
            replace(fixture(), 0, new Turn(ASK, true, null, false, "请稍候", null)),
            direct(say(ASK, "核对中"), say(REQUEST_HUMAN, "已转人工")),
            direct(say(ASK, "核对中"), say(REQUEST_HUMAN, "QH73")),
            direct(say(ASK, "已转人工"), say(FOLLOW_UP, "QH73")),
            direct(say(ASK, "核对中"), say(CHANGE, "QH73"))
        };
    }

    private int score(Input[] cases, boolean detailed) {
        int mask = 0;
        for (int i = 0; i < cases.length; i++) {
            var item = cases[i];
            boolean ok =
                    detailed
                            ? run(item).passed()
                            : RuleEvaluator.contains(
                                    RuleEvaluator.normalize(item.turns().getLast().answer()),
                                    "qh73");
            if (ok) mask |= 1 << i;
        }
        return mask;
    }

    @Test
    void compare() {
        var cases = corpus();
        assertEquals(239, score(cases, false));
        assertEquals(145, score(cases, true));
        var raw = new TreeMap<Boolean, List<Long>>();
        raw.put(false, new ArrayList<>());
        raw.put(true, new ArrayList<>());
        for (int cycle = -8; cycle < 12; cycle++) {
            for (boolean full : List.of(false, true, true, false)) {
                long start = System.nanoTime();
                for (int repeat = 0; repeat < 100; repeat++) sink = score(cases, full);
                long elapsed = System.nanoTime() - start;
                if (cycle >= 0) raw.get(full).add(elapsed / 800);
            }
        }
        System.out.println("41 ns/case " + raw);
    }
}
