package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.AttributionProbeTest.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.evaluation.EvalModel.Sample;
import io.cloudweave.evaluation.EvalRecords.Detail;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Local CPU and payload size only. No calls to an external model. */
class AttributionBench {
    private static final int REPEAT = 16;
    private volatile Object sink;

    @Test
    void compare() throws Exception {
        List<Sample> rows = new ArrayList<>();
        for (int i = 1; i <= 64; i++) {
            rows.add(
                    switch (i % 4) {
                        case 0 -> sample(i, "tools", .2, "recall", .1);
                        case 1 -> sample(i, "tools", .78);
                        case 2 -> sample(i, "task", 0d);
                        default -> sample(i, "tools", .1);
                    });
        }
        var root = context(rows);
        var base = root.jobs().getFirst();
        var p = root.suites().get(base.job().suiteId()).policy();
        var config = new AttributionProbe.Input(8, .8);
        var packet = PROBE.prepare(config, root);
        ObjectNode[] items = new ObjectNode[8];
        for (int i = 0; i < 8; i++) items[i] = item(i + 1, "tools", "TOOL", .92);
        var simulated = JSON.writeValueAsBytes(reply(items));
        var payload = JSON.writeValueAsBytes(packet);
        var analysis =
                (AttributionProbe.Analysis)
                        PROBE.interpret(config, root, JSON.readTree(simulated)).detail();
        if (analysis.eligible() != 48 || analysis.omitted() != 40 || analysis.actions().size() != 8)
            throw new AssertionError("入选范围变化");
        System.out.println("ATTRIBUTION_BYTES " + payload.length + " " + simulated.length);
        var orders = List.of("ABC", "BCA", "CAB", "CBA", "ACB", "BAC");
        for (int i = 0; i < 30; i++) {
            String order = orders.get(i % 6);
            long[] ns = new long[3];
            for (char c : order.toCharArray()) {
                var start = System.nanoTime();
                for (int j = 0; j < REPEAT; j++) {
                    var report = EvalReports.summarize(rows, p);
                    if (c == 'A') {
                        sink = report;
                        continue;
                    }
                    var fresh = new Detail(base.job(), rows, report, base.reviews());
                    var ctx =
                            new EvaluationContext(
                                    root.actor(), List.of(fresh), root.suites(), Map.of());
                    sink = JSON.writeValueAsBytes(PROBE.prepare(config, ctx));
                    if (c == 'C') sink = PROBE.interpret(config, ctx, JSON.readTree(simulated));
                }
                ns[c - 'A'] = System.nanoTime() - start;
            }
            if (i >= 12)
                System.out.println(
                        "ATTRIBUTION " + order + " " + ns[0] + " " + ns[1] + " " + ns[2]);
        }
    }
}
