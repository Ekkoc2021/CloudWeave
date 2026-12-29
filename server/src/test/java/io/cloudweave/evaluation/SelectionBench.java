package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.SelectionModuleTest.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/**
 * Entire decision replay, with immutable in-memory snapshots. No inference, database or network.
 */
class SelectionBench {
    private static final int REPEAT = 12;
    private volatile Assessment sink;

    @Test
    void compare() {
        var lab = new Experiment(4, 32);
        var module = lab.module();
        var ctx = lab.context();
        var configs = new ArrayList<SelectionModule.Input>();
        for (int k : List.of(1, 4, 8)) {
            var routes = new ArrayList<SelectionModule.Route>();
            int size = 32 / k;
            for (int i = 0; i < k; i++)
                routes.add(route("QUEUE" + i, i * size + 1, (i + 1) * size, .2, .2));
            configs.add(new SelectionModule.Input("MODEL", routes, .01, 3, 1_000_000, null));
        }
        var orders = List.of("ABC", "BCA", "CAB", "CBA", "ACB", "BAC");
        for (int i = 0; i < 30; i++) {
            String order = orders.get(i % 6);
            long[] ns = new long[3];
            for (char c : order.toCharArray()) {
                var input = configs.get(c - 'A');
                var start = System.nanoTime();
                for (int j = 0; j < REPEAT; j++) sink = module.assess(input, ctx);
                ns[c - 'A'] = System.nanoTime() - start;
                if (!sink.passed()
                        || sink.metrics().get("changedRoutes").intValue() != input.routes().size())
                    throw new AssertionError("业务分组选型检查失败");
            }
            if (i >= 12)
                System.out.println("SELECTION " + order + " " + ns[0] + " " + ns[1] + " " + ns[2]);
        }
    }
}
