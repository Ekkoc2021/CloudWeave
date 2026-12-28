package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.evaluation.EvalInputs.*;
import io.cloudweave.evaluation.EvalModel.*;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

/** Run explicitly with -Dtest=EvidenceBench. Test-fixture hydration is outside the timed region. */
class EvidenceBench {
    private static final int CASES = 32, BATCHES = 8, WARMUP = 12, ROUNDS = 24;
    private static final List<String> ORDERS = List.of("ABC", "BCA", "CAB", "ACB", "CBA", "BAC");
    private static final UUID SUITE = UUID.randomUUID();
    private static final Policy POLICY =
            new Policy(
                    .90,
                    1,
                    .05,
                    5000,
                    100_000_000,
                    List.of(
                            "execution",
                            "task",
                            "abstention",
                            "memoryConsistency",
                            "mcpArguments"));
    private final EvalEngine coarse =
            new EvalEngine(
                    List.of(new OutcomeEvaluator(), new RagEvaluator(), new BehaviorEvaluator()));
    private final EvalEngine detailed = new EvalEngine();
    private volatile List<Sample> blackHole;
    private volatile EvalReports.Report report;

    @Test
    void compare() throws IOException {
        List<Question> questions = new ArrayList<>();
        List<Trace> traces = new ArrayList<>();
        for (int i = 0; i < CASES; i++) {
            var f = new EvidenceEvaluatorTest.Fixture();
            f.question.put("id", "case-" + i);
            f.trace.put("id", "case-" + i);
            if (i % 2 == 1) f.turn(2).set("used", f.turn(0).get("used").deepCopy());
            if (i % 4 >= 2) ((ObjectNode) f.step(1).get("args")).put("ticket", "integer:v_case");
            var input = f.replay();
            questions.add(input.q());
            traces.add(input.t());
        }
        var draft = new Draft("cases", "合成对照", 0, List.copyOf(questions), POLICY);
        var launch = new Launch(SUITE, "回放", null, null, List.copyOf(traces), 1);
        for (int r = 0; r < WARMUP + ROUNDS; r++) {
            String order = ORDERS.get(r % ORDERS.size());
            var raw = new TreeMap<Character, Long>();
            for (char arm : order.toCharArray()) {
                long start = System.nanoTime();
                for (int b = 0; b < BATCHES; b++) grade(arm, draft, launch);
                raw.put(arm, System.nanoTime() - start);
                assertEquals(arm == 'A' ? 20 : 30, blackHole.getFirst().metrics().size());
                if (arm == 'C') {
                    assertFalse(report.passed());
                    assertEquals(2, report.alerts().size());
                }
            }
            if (r >= WARMUP)
                System.out.printf(
                        "E35 %s %d %d %d%n", order, raw.get('A'), raw.get('B'), raw.get('C'));
        }
    }

    private void grade(char arm, Draft draft, Launch launch) {
        var engine = arm == 'A' ? coarse : detailed;
        if (arm == 'C') {
            draft = draft.checked();
            launch = launch.checked(draft.questions());
        }
        var samples = new ArrayList<Sample>(CASES);
        for (int i = 0; i < CASES; i++) {
            var t = launch.traces().get(i);
            samples.add(new Sample(t, engine.evaluate(draft.questions().get(i), t)));
        }
        blackHole = samples;
        if (arm == 'C') report = EvalReports.summarize(samples, POLICY);
    }
}
