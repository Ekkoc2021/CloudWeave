package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.OptimizationModuleTest.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Run explicitly with -Dtest=OptimizationBench. Timed region excludes grading and I/O. */
class OptimizationBench {
    private static final int REPEAT = 16;
    private volatile Assessment sink;

    @Test
    void compare() {
        var batches = List.of(experiment(2, 32), experiment(6, 32), experiment(12, 32));
        var orders = List.of("ABC", "BCA", "CAB", "CBA", "ACB", "BAC");
        for (int i = 0; i < 30; i++) {
            String order = orders.get(i % 6);
            long[] ns = new long[3];
            for (char c : order.toCharArray()) {
                var request = batches.get(c - 'A');
                var start = System.nanoTime();
                for (int j = 0; j < REPEAT; j++) sink = MODULE.assess(CONFIG, request);
                ns[c - 'A'] = System.nanoTime() - start;
                if (!sink.passed()
                        || sink.metrics().get("candidates").intValue()
                                != request.jobs().size() / 2 - 1)
                    throw new AssertionError("配置比较实验输入或输出发生变化");
            }
            if (i >= 12)
                System.out.println(
                        "OPTIMIZATION " + order + " " + ns[0] + " " + ns[1] + " " + ns[2]);
        }
    }
}
