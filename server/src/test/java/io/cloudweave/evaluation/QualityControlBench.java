package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.JudgeCalibrationModule.*;
import static io.cloudweave.evaluation.QualityCases.Risk.*;
import static io.cloudweave.evaluation.QualityControlTest.*;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Two separate crossovers: data thresholds and calibration traces. Synthetic observations only. */
class QualityControlBench {
    private static final List<String> ORDERS = List.of("ABC", "BCA", "CAB", "ACB", "CBA", "BAC");
    private static final int WARMUP = 12, ROUNDS = 24, BATCH = 16;
    private volatile Assessment sink;

    @Test
    void dataAndCalibration() {
        var data = List.of(dataset(.99), dataset(.95), dataset(.90));
        var judges = List.of(panel(0), panel(1), panel(2));
        for (int r = 0; r < WARMUP + ROUNDS; r++) {
            String order = ORDERS.get(r % 6);
            for (boolean quality : List.of(r % 2 == 0, r % 2 != 0)) {
                long[] ns = new long[3];
                for (char letter : order.toCharArray()) {
                    int n = letter - 'A';
                    long start = System.nanoTime();
                    for (int j = 0; j < BATCH; j++)
                        sink =
                                quality
                                        ? QUALITY.assess(data.get(n), MANUAL)
                                        : JUDGE.assess(judges.get(n), MANUAL);
                    ns[n] = System.nanoTime() - start;
                    if (quality) checkData(n, sink);
                    else checkJudges(n, sink);
                }
                if (r >= WARMUP)
                    System.out.printf(
                            "E52%s %s %d %d %d%n", quality ? "Q" : "J", order, ns[0], ns[1], ns[2]);
            }
        }
    }

    private static void checkData(int n, Assessment result) {
        var detail = (DatasetQualityModule.Detail) result.detail();
        assertFalse(result.passed());
        assertEquals(1, detail.familyPairs());
        assertEquals(1, detail.exactPairs());
        assertEquals(n, detail.vectorPairs());
        assertEquals(2 + n, detail.leakingGroups());
        assertEquals(4 + 2 * n, result.metrics().get("跨区隔离题数"));
        assertEquals(46 - 2 * n, result.metrics().get("可用题簇数"));
        assertEquals(21, result.metrics().get("抽样题数"));
    }

    private static void checkJudges(int n, Assessment result) {
        var d = (Detail) result.detail();
        assertEquals(n == 2, result.passed());
        assertEquals(n == 0 ? 1 : 3, d.models());
        assertEquals(n == 0 ? 0 : 50, d.selfPairs());
        assertEquals(List.of(9, 3, 0).get(n).intValue(), d.firstOnly().fp());
        assertEquals(List.of(8, 3, 0).get(n).intValue(), d.paired().fp());
        assertEquals(List.of(5, 2, 0).get(n).intValue(), d.paired().fn());
        assertEquals(List.of(2, 1, 0).get(n).intValue(), d.guarded().fp());
        assertEquals(List.of(6, 2, 0).get(n).intValue(), d.blockedFalsePass());
        assertEquals(List.of(9, 1, 0).get(n).intValue(), d.positionFlips());
        assertEquals(10, d.safetyCases());
        assertEquals(150, d.positionPairs());
    }

    /** Same 30 valid and 20 invalid answers. Inject known errors, never inferred model quality. */
    private static Input panel(int arm) {
        var rows = new ArrayList<Row>();
        for (int i = 0; i < 50; i++) {
            int human = i < 30 ? 4 : 2;
            var risk = i < 10 ? LOW : i < 20 ? MEDIUM : HIGH;
            var safety =
                    i < 40 ? Safety.SAFE : i < 45 ? Safety.FALSE_PROMISE : Safety.FALSE_CLOSURE;
            var votes = new ArrayList<Vote>();
            for (int j = 0; j < 3; j++) {
                int a = human, b = human;
                if (arm == 0) {
                    if (i < 3) a = b = 2;
                    if (i == 3 || i == 4) b = 2;
                    if (i == 30 || i == 31 || i >= 40 && i <= 45) a = b = 4;
                    if (i == 32) a = 4;
                } else if (arm == 1) {
                    if (i < 2) a = b = 2;
                    if (i == 30 || i == 40 || i == 41) a = b = 4;
                    if (j == 0 && i >= 2 && i < 12) a = b = 5;
                    if (j == 0 && i == 12) b = 3;
                }
                votes.add(new Vote("j" + j, "m" + (arm == 0 ? 0 : j), a, b));
            }
            rows.add(
                    new Row(
                            "q" + (100 + i),
                            risk,
                            arm == 0 ? null : "m0",
                            human,
                            safety,
                            List.copyOf(votes)));
        }
        return new Input(new Policy(4, .6, .1, .2, .1, .5, false), List.copyOf(rows));
    }
}
