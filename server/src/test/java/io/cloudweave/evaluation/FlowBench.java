package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.evaluation.FlowModule.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Deliberately opt-in. Fixture construction and assertion overhead stay outside the clock. */
class FlowBench {
    private static final int BATCHES = 16, WARMUP = 12, ROUNDS = 24;
    private static final List<String> ORDERS = List.of("ABC", "BCA", "CAB", "ACB", "CBA", "BAC");
    private static final List<String> SCENES =
            List.of(
                    "OK",
                    "END",
                    "VERSION",
                    "SWAP",
                    "ROUTE",
                    "EXTRA",
                    "MISSING",
                    "WRONG",
                    "UNAUTHORIZED",
                    "STALE",
                    "OUT",
                    "EARLY",
                    "LATE",
                    "CANCEL_RETRY",
                    "GAP",
                    "STALE_RESTORE");
    private volatile int sink;
    private volatile Assessment report;

    @Test
    void compare() {
        List<Input> cases =
                SCENES.stream().map(fault -> FlowModuleTest.variant(fault).input()).toList();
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
                        "E42 %s %d %d %d%n", order, raw.get('A'), raw.get('B'), raw.get('C'));
        }
    }

    private boolean pass(char arm, Input input) {
        if (arm == 'C') {
            report = FlowModuleTest.MODULE.assess(input, null);
            return report.passed();
        }
        var p = input.plan();
        var trace = input.trace();
        if (!p.outcome().name().equals(trace.outcome())) return false;
        if (arm == 'A') return true;
        if (!p.ref().equals(trace.ref()) || p.path().size() != trace.points().size()) return false;
        for (int i = 0; i < p.path().size(); i++) {
            var wanted = p.path().get(i);
            var actual = trace.points().get(i);
            String next = i + 1 == p.path().size() ? "END" : p.path().get(i + 1).id();
            if (!wanted.id().equals(actual.id())
                    || wanted.kind() != actual.kind()
                    || !next.equals(actual.next())) return false;
        }
        return true;
    }
}
