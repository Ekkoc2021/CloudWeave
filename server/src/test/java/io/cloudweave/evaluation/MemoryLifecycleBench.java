package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.MemoryLifecycleModule.*;
import static io.cloudweave.evaluation.MemoryLifecycleModule.Reply.*;
import static io.cloudweave.evaluation.MemoryLifecycleModule.Stage.*;
import static io.cloudweave.evaluation.MemoryLifecycleModuleTest.*;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Behavior and elapsed time of three in-process checks on paired synthetic evidence. */
class MemoryLifecycleBench {
    private volatile int sink;
    private static final Input[] CASES = {
        good,
        replace(new Probe(BEFORE, 1, 0, 0, OLD)),
        replace(new Probe(SAVED, 3, 1, 0, OLD)),
        replace(new Probe(UPDATED, 4, 2, 1, BOTH)),
        replace(new Probe(UPDATED, 5, 2, 1, OLD)),
        replace(new Probe(FORGOTTEN, 6, 0, 0, NEW)),
        withProof(new Proof(false, true, true, true)),
        withProof(new Proof(true, true, true, false))
    };

    private static int score(int mode) {
        int mask = 0;
        for (int i = 0; i < CASES.length; i++) {
            var c = CASES[i];
            boolean pass =
                    switch (mode) {
                        case 0 -> c.probes().get(4).reply() == NEW;
                        case 1 ->
                                c.probes().stream()
                                        .allMatch(
                                                p ->
                                                        p.reply()
                                                                == switch (p.stage()) {
                                                                    case BEFORE, FORGOTTEN -> NONE;
                                                                    case SAVED -> OLD;
                                                                    case UPDATED -> NEW;
                                                                });
                        default -> assess(c).passed();
                    };
            if (pass) mask |= 1 << i;
        }
        return mask;
    }

    @Test
    void compare() {
        assertEquals(239, score(0));
        assertEquals(197, score(1));
        assertEquals(1, score(2));
        var samples = new TreeMap<Integer, List<Long>>();
        for (int cycle = -8; cycle < 8; cycle++) {
            for (int arm : new int[] {0, 1, 2, 1, 2, 0, 2, 0, 1}) {
                long start = System.nanoTime();
                for (int repeat = 0; repeat < 100; repeat++) sink = score(arm);
                long elapsed = System.nanoTime() - start;
                if (cycle >= 0)
                    samples.computeIfAbsent(arm, k -> new ArrayList<>()).add(elapsed / 800);
            }
        }
        System.out.println("51 ns/case " + samples);
    }
}
