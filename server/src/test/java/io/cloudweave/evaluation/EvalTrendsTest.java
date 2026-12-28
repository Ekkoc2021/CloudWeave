package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.EvalDecisions.*;
import static io.cloudweave.evaluation.EvalModel.*;
import static io.cloudweave.evaluation.EvalRecords.*;
import static io.cloudweave.evaluation.EvalTrends.*;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;

class EvalTrendsTest {
    static final UUID SUITE = new UUID(1, 1);
    static final Policy POLICY =
            new Policy(.65, .5, .1, 200, 10000, List.of("execution", "task", "abstention"));

    static Node score(String id, String metric) {
        return new Node(id, "SCORE", metric, .8, List.of());
    }

    static Node group(String id, String op, String... children) {
        return new Node(id, op, null, null, List.of(children));
    }

    static Graph shared() {
        return new Graph(
                "root",
                List.of(
                        group("root", "ALL", "a", "b"),
                        group("a", "ANY", "core", "task"),
                        group("b", "ALL", "core", "refuse"),
                        score("core", "execution"),
                        score("task", "task"),
                        score("refuse", "abstention")));
    }

    static Detail batch(int second, Double... values) {
        var n = values.length;
        var samples = new ArrayList<Sample>();
        for (int i = 0; i < n; i++) {
            Trace trace =
                    new Trace(
                            "q" + i,
                            "受保护文本",
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            false,
                            10,
                            30,
                            20,
                            "completed",
                            null);
            samples.add(
                    new Sample(
                            trace,
                            List.of(
                                    new Metric("execution", 1d, "ok"),
                                    new Metric("task", 1d, "ok"),
                                    new Metric("abstention", 1d, "ok"),
                                    new Metric("memory", values[i], "ok"))));
        }
        Job job =
                new Job(
                        new UUID(1, second),
                        "run",
                        SUITE,
                        "REPLAY",
                        null,
                        null,
                        null,
                        null,
                        "COMPLETED",
                        n,
                        n,
                        0,
                        Instant.EPOCH,
                        Instant.ofEpochSecond(second),
                        null);
        return new Detail(job, samples, EvalReports.summarize(samples, POLICY), List.of());
    }

    static Request input(List<Detail> details) {
        return new Request(
                details.stream().map(d -> d.job().id()).toList(), shared(), "memory", .7, .1);
    }

    static Detail with(Detail d, UUID suite, String mode, UUID judge, ExternalCapture capture) {
        var j = d.job();
        return new Detail(
                new Job(
                        j.id(),
                        j.name(),
                        suite,
                        mode,
                        j.agentKey(),
                        j.releaseId(),
                        judge == null ? null : "judge",
                        judge,
                        j.status(),
                        j.done(),
                        j.total(),
                        j.priority(),
                        j.createdAt(),
                        j.finishedAt(),
                        j.error(),
                        capture),
                d.samples(),
                d.report(),
                d.reviews());
    }

    @Test
    void sharedSubgraphIsEvaluatedOnceInDependencyOrder() {
        var answer = evaluate(shared(), batch(1, 1d).report());
        assertEquals("PASS", answer.state());
        assertEquals(
                List.of("core", "task", "a", "refuse", "b", "root"),
                answer.steps().stream().map(Step::id).toList());
        assertThrows(UnsupportedOperationException.class, () -> validate(shared()).nodes().clear());
    }

    @Test
    void missingEvidenceDominatesEvenSuccessfulOr() {
        var nodes =
                List.of(group("x", "ANY", "a", "b"), score("a", "execution"), score("b", "memory"));
        var g = new Graph("x", nodes);
        assertEquals("MISSING", evaluate(g, batch(1, 1d, null).report()).state());
        assertEquals("MISSING", evaluate(g, batch(1, (Double) null).report()).state());
        assertEquals("PASS", evaluate(g, batch(1, .5).report()).state());
        var and = new Graph("x", List.of(group("x", "ALL", "a", "b"), nodes.get(1), nodes.get(2)));
        assertEquals("FAIL", evaluate(and, batch(1, .5).report()).state());
        assertEquals("PASS", evaluate(and, batch(1, .8).report()).state());
    }

    @Test
    void rejectsCyclesOrphansUnknownOpsAndMalformedLeaves() {
        var x = score("x", "task");
        for (var g :
                List.of(
                        new Graph("x", List.of(x, x)),
                        new Graph("x", List.of(x, score("z", "judge"))),
                        new Graph("z", List.of(x)),
                        new Graph("x", List.of(score("x", "notRegistered"))),
                        new Graph("x", List.of(new Node("x", "SCRIPT", null, null, null))),
                        new Graph("x", List.of(new Node("x", "SCORE", "task", Double.NaN, null))),
                        new Graph("x", List.of(new Node("x", "SCORE", "task", 1d, List.of("a")))),
                        new Graph("x", List.of(group("x", "ALL", "a", "a"), score("a", "task"))),
                        new Graph("x", List.of(group("x", "ANY", "a", "z"), score("a", "task"))),
                        new Graph(
                                "x",
                                List.of(
                                        group("x", "ANY", "a", "b"),
                                        group("a", "ALL", "x", "b"),
                                        score("b", "task"))),
                        new Graph("x", List.of(group("x", "ALL", "a"))),
                        new Graph(
                                "x", List.of(group("x", "ALL", "a", "b", "c", "d", "e", "f", "g"))),
                        new Graph("x", Collections.nCopies(25, x))))
            assertThrows(Fault.class, () -> validate(g));
    }

    @Test
    void longestPathThroughAlreadyMemoizedNodeStillCounts() {
        var nodes =
                new ArrayList<>(
                        List.of(
                                score("s", "task"),
                                score("t", "judge"),
                                group("a", "ALL", "s", "t"),
                                group("b", "ANY", "a", "s"),
                                group("c", "ALL", "b", "t"),
                                group("d", "ANY", "c", "t"),
                                group("e", "ALL", "a", "d")));
        validate(new Graph("e", nodes));
        nodes.add(group("f", "ANY", "a", "e"));
        assertThrows(Fault.class, () -> validate(new Graph("f", nodes)));
    }

    @Test
    void cumulativeDropDetectedEvenWhenAdjacentDropsAreAllowed() {
        var rows = List.of(batch(3, .74), batch(1, .9), batch(2, .8));
        var result = analyze(input(rows), rows);
        var points = result.points();
        assertTrue(result.advisoryOnly());
        assertEquals(new UUID(1, 1), points.getFirst().job());
        assertNull(points.getFirst().first());
        assertTrue(points.get(1).alerts().isEmpty());
        assertEquals(-.06, points.getLast().previous().delta(), 1e-12);
        assertEquals(-.16, points.getLast().first().delta(), 1e-12);
        assertEquals(List.of("q0"), points.getLast().first().regressions());
        assertEquals(1, points.getLast().alerts().size());
        assertTrue(points.getLast().alerts().getFirst().contains("首批"));
        assertFalse(result.toString().contains("受保护文本"));
    }

    @Test
    void newlyMissingCasesCannotInflatePairedDelta() {
        var rows = List.of(batch(1, 1d, .2), batch(2, 1d, null), batch(3, null, null));
        var points = analyze(input(rows), rows).points();
        assertTrue(points.getFirst().alerts().getFirst().contains("最低分"));
        assertEquals(1, points.get(1).measured());
        assertEquals(1d, points.get(1).score());
        assertEquals(0d, points.get(1).previous().delta());
        assertEquals(List.of("q1"), points.get(1).previous().missing());
        assertNull(points.getLast().score());
        assertNull(points.getLast().first().delta());
        assertFalse(points.getLast().alerts().isEmpty());
    }

    @Test
    void graphCannotOverrideFailedCostGate() {
        var d = batch(1, .9);
        var strict = new Policy(.65, 1, .1, 100, 10, POLICY.requiredMetrics());
        var rows =
                List.of(
                        new Detail(
                                d.job(),
                                d.samples(),
                                EvalReports.summarize(d.samples(), strict),
                                List.of()));
        var point = analyze(input(rows), rows).points().getFirst();
        assertFalse(point.reportPassed());
        assertEquals("PASS", point.decision().state());
        assertFalse(point.alerts().isEmpty());
    }

    @Test
    void rejectsUnrelatedMissingOrIncomparableData() {
        var a = batch(1, .82);
        var b = batch(2, .9);
        var both = List.of(a, b);
        var req = input(both);
        assertThrows(Fault.class, () -> analyze(req, List.of(a)));
        assertThrows(Fault.class, () -> analyze(req, List.of(a, a)));
        assertThrows(Fault.class, () -> analyze(req, List.of(a, batch(3, .9))));
        assertThrows(Fault.class, () -> analyze(req, List.of(a, batch(2, .9, .8))));
        assertThrows(
                Fault.class,
                () -> analyze(req, List.of(a, new Detail(b.job(), b.samples(), null, List.of()))));
        assertThrows(
                Fault.class,
                () -> analyze(req, List.of(a, with(b, UUID.randomUUID(), "REPLAY", null, null))));
        assertThrows(
                Fault.class, () -> analyze(req, List.of(a, with(b, SUITE, "LIVE", null, null))));
        assertThrows(
                Fault.class,
                () ->
                        analyze(
                                req,
                                List.of(
                                        with(a, SUITE, "LIVE", UUID.randomUUID(), null),
                                        with(b, SUITE, "LIVE", UUID.randomUUID(), null))));
        var json = new ExternalCapture("service", "v1", "HTTP_JSON", false, false);
        var chat = new ExternalCapture("service", "v1", "OPENAI_CHAT", false, false);
        var external = with(a, SUITE, "REPLAY", null, json);
        assertThrows(Fault.class, () -> analyze(req, List.of(external, b)));
        assertThrows(
                Fault.class,
                () -> analyze(req, List.of(external, with(b, SUITE, "REPLAY", null, chat))));
        assertNull(
                analyze(req, List.of(external, with(b, SUITE, "REPLAY", null, json)))
                        .points()
                        .getFirst()
                        .costNano());
    }

    @Test
    void boundedAnalysisRequestRejectsBrokenPolicy() {
        var ids = List.of(UUID.randomUUID());
        assertThrows(Fault.class, () -> new Request(List.of(), shared(), "task", .9, .1).checked());
        assertThrows(
                Fault.class,
                () ->
                        new Request(
                                        Collections.nCopies(2, ids.getFirst()),
                                        shared(),
                                        "task",
                                        .8,
                                        .1)
                                .checked());
        assertThrows(
                Fault.class,
                () ->
                        new Request(
                                        IntStream.range(0, 13)
                                                .mapToObj(i -> new UUID(1, i))
                                                .toList(),
                                        shared(),
                                        "task",
                                        .8,
                                        .1)
                                .checked());
        assertThrows(
                Fault.class,
                () -> new Request(ids, shared(), "task", .9, Double.POSITIVE_INFINITY).checked());
        assertThrows(Fault.class, () -> new Request(ids, shared(), "task", -1d, .1).checked());
        assertThrows(
                Fault.class, () -> new Request(ids, shared(), "vendorScript", .9, .1).checked());
        assertThrows(Fault.class, () -> new Request(ids, null, "task", .9, .1).checked());
    }
}
