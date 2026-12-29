package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Paired in-memory alert strategies. Excludes HTTP, database polling and model work. */
class AlertScoringBench {
    private static final AlertScoring.Spec RULE =
            new AlertScoring.Spec(UUID.randomUUID(), "task", .8, .05, 60, true);
    private volatile int sink;

    private record Pair(Map<String, Double> baseline, Map<String, Double> current) {}

    private static Pair sample(double old, double now, int missing) {
        Map<String, Double> a = new LinkedHashMap<>(), b = new LinkedHashMap<>();
        for (int i = 0; i < 100; i++) {
            String key = "ticket" + i;
            a.put(key, old);
            b.put(key, i < missing ? null : now);
        }
        return new Pair(a, b);
    }

    private static final List<Pair> DATA =
            List.of(
                    sample(.9, .89, 0),
                    sample(.72, .71, 0),
                    sample(.98, .91, 0),
                    sample(.92, .74, 0),
                    sample(.9, .9, 1),
                    sample(.85, .8, 0),
                    sample(.8, .8, 100),
                    sample(1, 1, 0));

    private static double mean(Map<String, Double> scores) {
        return scores.values().stream()
                .filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue)
                .average()
                .orElse(Double.NaN);
    }

    private static int alerts(int method) {
        int mask = 0;
        for (int i = 0; i < DATA.size(); i++) {
            var p = DATA.get(i);
            boolean fired =
                    switch (method) {
                        case 0 -> RULE.low(mean(p.current));
                        case 1 -> RULE.dropped(mean(p.baseline), mean(p.current));
                        default ->
                                !AlertScoring.compare(RULE, p.baseline, p.current)
                                        .failed()
                                        .isEmpty();
                    };
            if (fired) mask |= 1 << i;
        }
        return mask;
    }

    @Test
    void compare() {
        assertEquals(10, alerts(0));
        assertEquals(12, alerts(1));
        assertEquals(94, alerts(2));
        var times = new TreeMap<Integer, List<Long>>();
        for (int cycle = -8; cycle < 8; cycle++) {
            for (int arm : new int[] {0, 1, 2, 1, 2, 0, 2, 0, 1}) {
                long begin = System.nanoTime();
                for (int i = 0; i < 50; i++) sink = alerts(arm);
                long elapsed = System.nanoTime() - begin;
                if (cycle >= 0)
                    times.computeIfAbsent(arm, k -> new ArrayList<>()).add(elapsed / 400);
            }
        }
        System.out.println("54 ns/batch " + times);
    }
}
