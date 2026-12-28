package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.EvalTrendsTest.*;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.stream.IntStream;

/** Run explicitly with -Dtest=EvalInsightsBench. Timed region excludes grading and I/O. */
class EvalInsightsBench {
    private static final int REPEAT = 64;
    private volatile EvalTrends.Result sink;

    @Test
    void compare() {
        Double[] values = new Double[64];
        Arrays.fill(values, .85);
        var rows = IntStream.rangeClosed(1, 12).mapToObj(i -> batch(i, values)).toList();
        var orders = List.of("ABC", "BCA", "CAB", "CBA", "ACB", "BAC");
        for (int i = 0; i < 30; i++) {
            String order = orders.get(i % 6);
            long[] ns = new long[3];
            for (char c : order.toCharArray()) {
                int size =
                        switch (c) {
                            case 'A' -> 1;
                            case 'B' -> 4;
                            default -> 12;
                        };
                var jobs = rows.subList(0, size);
                var request = input(jobs);
                var start = System.nanoTime();
                for (int j = 0; j < REPEAT; j++) sink = EvalTrends.analyze(request, jobs);
                ns[c - 'A'] = System.nanoTime() - start;
                if (sink.points().size() != size || !sink.points().getLast().alerts().isEmpty())
                    throw new AssertionError("趋势实验输入或输出发生变化");
            }
            if (i >= 12)
                System.out.println("INSIGHTS " + order + " " + ns[0] + " " + ns[1] + " " + ns[2]);
        }
    }
}
