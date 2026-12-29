package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.evaluation.TerminalModule.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Deliberately opt-in. Fixture construction and assertion overhead stay outside the clock. */
class TerminalBench {
    private static final int BATCHES = 16, WARMUP = 12, ROUNDS = 24;
    private static final List<String> ORDERS = List.of("ABC", "BCA", "CAB", "ACB", "CBA", "BAC");
    private static final List<String> SCENES =
            List.of(
                    "OK",
                    "AFTER",
                    "INVENTED",
                    "RESULT",
                    "OTHER",
                    "OLD_RECEIPT",
                    "DUPLICATE",
                    "ORDER",
                    "SIDE",
                    "NO_EFFECT",
                    "NO_PROOF",
                    "CAUSE",
                    "LATE",
                    "CROSS",
                    "OLD",
                    "ID");
    private volatile int sink;
    private volatile Assessment report;

    @Test
    void compare() {
        List<Input> cases =
                SCENES.stream().map(fault -> TerminalModuleTest.variant(fault).input()).toList();
        for (int r = 0; r < WARMUP + ROUNDS; r++) {
            String order = ORDERS.get(r % ORDERS.size());
            var raw = new TreeMap<Character, Long>();
            for (char arm : order.toCharArray()) {
                long start = System.nanoTime();
                int accepted = 0;
                for (int b = 0; b < BATCHES; b++) {
                    for (var input : cases) if (pass(arm, input)) accepted++;
                    sink = accepted;
                }
                raw.put(arm, System.nanoTime() - start);
                assertEquals(BATCHES * (arm == 'A' ? 15 : arm == 'B' ? 11 : 1), sink);
            }
            if (r >= WARMUP)
                System.out.printf(
                        "E40 %s %d %d %d%n", order, raw.get('A'), raw.get('B'), raw.get('C'));
        }
    }

    private boolean pass(char arm, Input input) {
        if (arm == 'C') {
            report = TerminalModuleTest.MODULE.assess(input, null);
            return report.passed();
        }
        var e = input.expected();
        var o = input.observed();
        if (!e.after().equals(o.after())) return false;
        if (arm == 'A') return true;
        return o.events().stream()
                .anyMatch(
                        x ->
                                x.step() == Step.STATUS
                                        && x.outcome() == e.outcome()
                                        && e.authority().equals(x.authority())
                                        && e.ticket().equals(x.ticket())
                                        && e.action().equals(x.action())
                                        && e.after().version().equals(x.version()));
    }
}
