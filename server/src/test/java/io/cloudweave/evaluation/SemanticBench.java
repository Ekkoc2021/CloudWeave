package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.SemanticProbe.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Deliberately opt-in. Fixture construction and assertion overhead stay outside the clock. */
class SemanticBench {
    private static final int BATCHES = 16, WARMUP = 12, ROUNDS = 24;
    private static final List<String> ORDERS = List.of("ABC", "BCA", "CAB", "ACB", "CBA", "BAC");
    private static final List<String> SCENES =
            List.of(
                    "OK",
                    "CONTRA",
                    "LACK",
                    "FORGED",
                    "WRONG_INDEX",
                    "FORGED_GOLD",
                    "OMIT",
                    "EXTRA",
                    "TYPE",
                    "REWRITE",
                    "DUPLICATE",
                    "GOLD",
                    "LOW_CONTEXT",
                    "NOISE",
                    "MERGED",
                    "NULL_GOLD");
    private volatile int sink;
    private volatile Assessment report;

    private record Case(Input input, JsonNode response) {}

    private static Case scene(String fault) {
        var f = SemanticProbeTest.variant(fault);
        return new Case(f.input(), f.response);
    }

    @Test
    void compare() {
        List<Case> cases = SCENES.stream().map(SemanticBench::scene).toList();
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
                assertEquals(BATCHES * (arm == 'A' ? 14 : arm == 'B' ? 12 : 1), sink);
            }
            if (r >= WARMUP)
                System.out.printf(
                        "E49 %s %d %d %d%n", order, raw.get('A'), raw.get('B'), raw.get('C'));
        }
    }

    private boolean pass(char arm, Case c) {
        if (arm == 'C') {
            try {
                report =
                        SemanticProbeTest.PROBE.interpret(
                                c.input(), SemanticProbeTest.MANUAL, c.response());
                return report.passed();
            } catch (Fault invalid) {
                if (invalid.status != 400) throw invalid;
                report = null;
                return false;
            }
        }
        for (var row : c.response().get("claims")) {
            if (!row.get("verdict").asText().equals("SUPPORTED")) return false;
            if (arm == 'B') {
                var contexts = c.input().contexts();
                var evidence = row.get("evidence");
                if (evidence.isEmpty()) return false;
                for (var quote : evidence) {
                    int index = quote.get("index").asInt() - 1;
                    if (index < 0
                            || index >= contexts.size()
                            || !contexts.get(index).contains(quote.get("quote").asText()))
                        return false;
                }
            }
        }
        return true;
    }
}
