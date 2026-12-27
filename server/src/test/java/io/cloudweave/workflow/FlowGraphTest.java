package io.cloudweave.workflow;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.workflow.FlowDefinition.*;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

class FlowGraphTest {
    private final FlowGraph engine = new FlowGraph();

    private Node call(String id, String input, String next) {
        return new Node(
                id,
                Kind.AGENT,
                id,
                input,
                next,
                List.of(new Job("chat", null)),
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                0,
                null);
    }

    private Node route() {
        return new Node(
                "choose",
                Kind.ROUTE,
                "分类",
                "input",
                "other",
                List.of(),
                Operator.CONTAINS,
                "专线",
                "line",
                null,
                null,
                null,
                0,
                0,
                null);
    }

    private FlowDefinition plan(Node... nodes) {
        return new FlowDefinition("测试", nodes[0].id(), 30, "独立", List.of(nodes));
    }

    @Test
    void realGraphRoutesAndResumesAtCursor() {
        var def =
                plan(
                        route(),
                        call("line", "last", "format"),
                        call("other", "last", "END"),
                        new Node(
                                "format",
                                Kind.FORMAT,
                                "结果",
                                "line",
                                "END",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                "答复 {value}",
                                0,
                                0,
                                null));
        def.check();
        var id = UUID.randomUUID();
        var t = engine.advance(def, id, "choose", "专线故障", List.of(), List.of());
        assertThat(t.cursor()).isEqualTo("line");
        assertThat(t.status()).isEqualTo("RUNNING");
        var restored = engine.advance(def, id, t.cursor(), "专线故障", t.points(), List.of("ok"));
        assertThat(restored.status()).isEqualTo("COMPLETED");
        assertThat(restored.points().getLast().content()).isEqualTo("答复 ok");
        assertThat(
                        engine.advance(def, UUID.randomUUID(), "choose", "套餐", List.of(), List.of())
                                .cursor())
                .isEqualTo("other");
    }

    @Test
    void cannotReadSiblingOrMissingOutput() {
        var def = plan(route(), call("line", "last", "other"), call("other", "line", "END"));
        assertThatThrownBy(def::check).isInstanceOf(Fault.class);
    }

    @Test
    void rejectsCyclesDanglingAndUnreachable() {
        for (var bad :
                List.of(
                        plan(call("a", "last", "a")),
                        plan(call("a", "input", "missing")),
                        plan(call("a", "input", "END"), call("b", "last", "END"))))
            assertThatThrownBy(bad::check).isInstanceOf(Fault.class);
    }

    @Test
    void stableUniqueAndIncompleteBarrier() {
        var fan =
                new Node(
                        "fan",
                        Kind.PARALLEL,
                        "汇聚",
                        "input",
                        "END",
                        List.of(new Job("a", "一"), new Job("b", "二")),
                        null,
                        null,
                        null,
                        Merge.UNIQUE,
                        null,
                        null,
                        0,
                        0,
                        null);
        var def = plan(fan);
        def.check();
        assertThat(FlowGraph.merge(fan, List.of("a", "a"))).isEqualTo("a");
        assertThat(FlowGraph.merge(fan, List.of("b", "a"))).isEqualTo("b\na");
        assertThatThrownBy(
                        () ->
                                engine.advance(
                                        def,
                                        UUID.randomUUID(),
                                        "fan",
                                        "i",
                                        List.of(),
                                        List.of("a")))
                .isInstanceOf(Fault.class);
    }

    @Test
    void noSilentTruncation() {
        assertThatThrownBy(() -> FlowGraph.bounded("界".repeat(16001))).isInstanceOf(Fault.class);
    }

    @Test
    void cronBoundariesAreUtc() {
        assertThat(FlowSchedules.next("0 */5 * * * *", Instant.parse("2026-01-01T11:59:59Z")))
                .isEqualTo(Instant.parse("2026-01-01T12:00:00Z"));
        assertThatThrownBy(() -> FlowSchedules.next("* * * * * *", Instant.now()))
                .isInstanceOf(Fault.class);
    }
}
