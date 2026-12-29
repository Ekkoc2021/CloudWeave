package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.MediaModule.*;
import static io.cloudweave.evaluation.MediaModuleTest.*;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Paired synthetic cases. The baseline sees only the final answer. */
class MediaBench {
    private volatile int sink;

    private static Input[] corpus() {
        return new Input[] {
            fixture(),
            inputs(sample("青河南区", "请改成北区", "青禾北区", 500L, 2100L)),
            inputs(sample("青禾南区", "请改成西区", "青禾北区", 500L, 2100L)),
            inputs(sample("青禾南区", "请改成北区", "青禾南区，青禾北区", 500L, 2100L)),
            inputs(sample("青禾南区", "请改成北区", "青禾北区", 1001L, 2100L)),
            inputs(sample("青禾南区", "请改成北区", "青禾北区", 500L, 2201L)),
            inputs(sample("青禾南区", "请改成北区", "青禾北区", 500L, null)),
            inputs(sample("青禾南区", "请改成北区", "青禾南区", 500L, 2100L))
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
                                    RuleEvaluator.normalize(item.cases().getFirst().answer()),
                                    "青禾北区");
            if (ok) mask |= 1 << i;
        }
        return mask;
    }

    @Test
    void compare() {
        var cases = corpus();
        assertEquals(127, score(cases, false));
        assertEquals(1, score(cases, true));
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
        System.out.println("46 ns/case " + raw);
    }
}
