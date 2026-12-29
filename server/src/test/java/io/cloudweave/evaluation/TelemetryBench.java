package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.TelemetryModuleTest.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Run explicitly with -Dtest=TelemetryBench. Timed region excludes grading and I/O. */
class TelemetryBench {
    private static final int REPEAT = 32;
    private volatile Assessment sink;

    @Test
    void compare() {
        var batches = List.of(batch(1), batch(8), batch(32));
        var orders = List.of("ABC", "BCA", "CAB", "CBA", "ACB", "BAC");
        for (int i = 0; i < 30; i++) {
            String order = orders.get(i % 6);
            long[] ns = new long[3];
            for (char c : order.toCharArray()) {
                var request = batches.get(c - 'A');
                var start = System.nanoTime();
                for (int j = 0; j < REPEAT; j++) sink = MODULE.assess(request, ADMIN);
                ns[c - 'A'] = System.nanoTime() - start;
                if (!sink.passed()
                        || sink.metrics().get("spans").intValue() != spans(request).size())
                    throw new AssertionError("调用链实验输入或输出发生变化");
            }
            if (i >= 12)
                System.out.println("TELEMETRY " + order + " " + ns[0] + " " + ns[1] + " " + ns[2]);
        }
    }
}
