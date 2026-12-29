package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.evaluation.OptimizationModule.*;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

class OptimizationModuleTest {
    static final OptimizationModule MODULE = new OptimizationModule();
    static final Actor ADMIN = new Actor("lab", "app", "user", true, Set.of(), Set.of());
    static final Input CONFIG = MODULE.example();
    static final Policy POLICY =
            new Policy(.5, 1, .5, 500, 1_000_000, List.of("execution", "task", "abstention"));
    static final String SECRET = "private-prompt";
    static final String MODEL = "private-model@1";
    static final Instant T = Instant.ofEpochSecond(1);

    static UUID id(long n) {
        return new UUID(0, n);
    }

    static AgentSpec agent(int timeout, String model, String prompt) {
        return new AgentSpec(
                "label",
                "description",
                prompt,
                AgentSpec.Mode.CHAT,
                null,
                3,
                0,
                timeout,
                List.of(),
                "",
                List.of(),
                model,
                List.of(),
                null,
                null,
                null,
                null,
                null);
    }

    static Suite suite(int set, int count) {
        var rows = new ArrayList<Question>();
        for (int i = 1; i <= count; i++) {
            rows.add(question("q" + set + "-" + i, "private-case" + set + "-" + i));
        }
        return new Suite(id(set), "q" + set, "suite", 1, rows, POLICY, T);
    }

    static Question question(String id, String text) {
        return new Question(
                id,
                text,
                Map.of(),
                List.of("ok"),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                false,
                "");
    }

    static Detail detail(Suite suite, int pos, int speed, String mode, String judge, Integer fail) {
        var rows = new ArrayList<Sample>();
        int i = 0;
        for (var q : suite.questions()) {
            i++;
            boolean failed = Objects.equals(i, fail);
            Trace t =
                    new Trace(
                            q.id(),
                            "",
                            List.of(),
                            List.of(),
                            List.of(),
                            null,
                            null,
                            false,
                            speed,
                            25,
                            speed * 10L,
                            "completed",
                            id(
                                    5000
                                            + pos * 1000L
                                            + suite.id().getLeastSignificantBits() * 100
                                            + i));
            rows.add(
                    new Sample(
                            t,
                            List.of(
                                    new Metric("task", failed ? 0d : 1d, ""),
                                    new Metric("execution", 1d, ""),
                                    new Metric("abstention", 1d, ""))));
        }
        int n = rows.size();
        var job =
                new Job(
                        id(1000 + suite.id().getLeastSignificantBits() * 100 + pos),
                        "job",
                        suite.id(),
                        mode,
                        "agent" + pos,
                        id(100 + pos),
                        judge,
                        judge == null ? null : id(10000),
                        "COMPLETED",
                        n,
                        n,
                        0,
                        T,
                        T,
                        null);
        return new Detail(job, rows, EvalReports.summarize(rows, POLICY), List.of());
    }

    static EvaluationContext experiment(int n, int count) {
        var a = suite(1, count);
        var b = suite(2, count);
        var releases = new LinkedHashMap<UUID, AgentSpec>();
        var jobs = new ArrayList<Detail>();
        for (var s : List.of(a, b))
            for (int i = 0; i < n; i++) {
                var spec =
                        switch (i) {
                            case 0 -> agent(40, MODEL, SECRET);
                            case 1 -> agent(35, MODEL, SECRET);
                            case 2 -> agent(45, MODEL, SECRET);
                            default -> agent(40, "model-test@" + i, SECRET);
                        };
                releases.put(id(100 + i), spec);
                jobs.add(detail(s, i, 100 - 5 * i, "LIVE", null, null));
            }
        return new EvaluationContext(ADMIN, jobs, Map.of(a.id(), a, b.id(), b), releases);
    }

    static EvaluationContext jobs(EvaluationContext from, List<Detail> jobs) {
        return new EvaluationContext(ADMIN, jobs, from.suites(), from.releases());
    }

    static EvaluationContext with(EvaluationContext from, int pos, Detail detail) {
        var list = new ArrayList<>(from.jobs());
        list.set(pos, detail);
        return jobs(from, list);
    }

    static Choice compare(EvaluationContext ctx) {
        return (Choice) MODULE.assess(CONFIG, ctx).detail();
    }

    @Test
    void generatesBoundedAlternativesWithNoRawPrompt() {
        var ctx = experiment(2, 2);
        var single = jobs(ctx, ctx.jobs().subList(0, 1));
        var request = new Input("GENERATE", .6, .2, .2, 0, 2);
        var result = MODULE.assess(request, single);
        var draft = (Draft) result.detail();
        assertEquals(4, draft.proposals().size());
        assertFalse(result.toString().contains(SECRET));
        var suffix =
                draft.proposals().stream()
                        .filter(p -> p.operation().equals("APPEND_LINE"))
                        .findFirst()
                        .orElseThrow();
        var modified = agent(40, MODEL, SECRET + "\n" + suffix.after());
        assertEquals(suffix, AgentVariants.match(ctx.releases().get(id(100)), modified));
        var rag =
                new AgentSpec(
                        "name",
                        "description",
                        "prompt",
                        AgentSpec.Mode.RAG,
                        "base",
                        1,
                        0,
                        100,
                        List.of(),
                        "",
                        List.of());
        var choices = AgentVariants.generate(rag);
        assertEquals(4, choices.size());
        assertTrue(
                choices.stream().anyMatch(c -> c.field().equals("topK") && c.after().equals("2")));
        assertEquals(1, AgentVariants.generate(agent(5, MODEL, "x".repeat(8000))).size());
    }

    @Test
    void onlyOneControlledFieldCanDiffer() {
        var base = agent(40, MODEL, SECRET);
        assertThrows(Fault.class, () -> AgentVariants.match(base, agent(35, "model@2", SECRET)));
        assertThrows(Fault.class, () -> AgentVariants.match(base, agent(40, "model", SECRET)));
        assertThrows(Fault.class, () -> AgentVariants.match(base, agent(40, MODEL, "custom")));
        assertThrows(Fault.class, () -> AgentVariants.match(base, agent(5, MODEL, SECRET)));
        assertThrows(Fault.class, () -> AgentVariants.match(base, base));
        var tools =
                new AgentSpec(
                        "name",
                        "description",
                        SECRET,
                        AgentSpec.Mode.AGENT,
                        null,
                        3,
                        0,
                        35,
                        List.of("extra"),
                        "",
                        List.of());
        assertThrows(Fault.class, () -> AgentVariants.match(base, tools));
    }

    @Test
    void devRankingAndHoldoutUseActualSnapshots() {
        var context = experiment(3, 2);
        var selected = compare(context);
        assertEquals("REVIEW_ONLY", selected.decision());
        assertEquals(id(102), selected.lockedRelease());
        assertEquals("45", selected.review().after());
        assertEquals(.04, selected.holdout().finalist().gain(), 1e-8);
        var other = compare(experiment(4, 2));
        assertEquals("modelRef", other.review().field());
        assertFalse(other.toString().contains("private-"));
    }

    @Test
    void holdoutCannotReplaceDevWinner() {
        var context = experiment(3, 2);
        var fail = with(context, 5, detail(suite(2, 2), 2, 50, "LIVE", null, 1));
        var choice = compare(fail);
        assertEquals(id(102), choice.lockedRelease());
        assertNull(choice.review());
        assertEquals("RETAIN_BASELINE", choice.decision());
        assertTrue(choice.holdout().finalist().blockers().contains("存在单题任务退化"));
        var high = with(context, 4, detail(suite(2, 2), 1, 10, "LIVE", null, null));
        assertEquals(id(102), compare(high).lockedRelease());
    }

    @Test
    void tiedOrWeakDevEvidenceNeverShowsHoldout() {
        var ctx = experiment(3, 2);
        var tied = with(ctx, 2, detail(suite(1, 2), 2, 95, "LIVE", null, null));
        assertNull(compare(tied).holdout());
        var weak = MODULE.assess(new Input("COMPARE", .6, .2, .2, .2, 2), ctx);
        assertFalse(weak.passed());
        assertNull(((Choice) weak.detail()).holdout());
        var same = with(experiment(2, 2), 1, detail(suite(1, 2), 1, 100, "LIVE", null, null));
        assertNull(compare(same).review());
    }

    @Test
    void missingTelemetryAndOverBudgetAndReworkBlockReview() {
        var ctx = experiment(2, 2);
        for (int delay : List.of(0, 600)) {
            var broken = with(ctx, 1, detail(suite(1, 2), 1, delay, "LIVE", null, null));
            assertNull(compare(broken).lockedRelease());
        }
        var first = ctx.jobs().getFirst();
        var b = ctx.jobs().get(1);
        var rework =
                new Detail(
                        b.job(),
                        b.samples(),
                        b.report(),
                        List.of(new Review(first.job().id(), "REWORK", "private-note", T)));
        var blocked = compare(with(ctx, 1, rework));
        assertNull(blocked.review());
        assertFalse(blocked.toString().contains("private-note"));
    }

    @Test
    void rejectsLeakedQuestionTextAndFamily() {
        var ctx = experiment(2, 2);
        for (var first :
                List.of(
                        question("q2-1", " ＰＲＩＶＡＴＥ case1 1！"),
                        question("q1-1.v37-scene", "fresh"))) {
            var rows = List.of(first, question("q2-2", "other"));
            var contaminated = new Suite(id(2), "b", "s", 1, rows, POLICY, T);
            var altered = new ArrayList<>(ctx.jobs().subList(0, 2));
            for (int i = 0; i < 2; i++)
                altered.add(detail(contaminated, i, 100 - i, "LIVE", null, null));
            var copy =
                    new EvaluationContext(
                            ADMIN,
                            altered,
                            Map.of(id(1), suite(1, 2), id(2), contaminated),
                            ctx.releases());
            assertThrows(Fault.class, () -> compare(copy));
        }
    }

    @Test
    void rejectsReplayWrongOrderAndJudgeMismatch() {
        var ctx = experiment(2, 2);
        assertThrows(
                Fault.class,
                () -> compare(with(ctx, 1, detail(suite(1, 2), 1, 50, "REPLAY", null, null))));
        assertThrows(
                Fault.class,
                () -> compare(with(ctx, 3, detail(suite(2, 2), 1, 50, "LIVE", "judge", null))));
        var list = new ArrayList<>(ctx.jobs());
        Collections.swap(list, 2, 3);
        assertThrows(Fault.class, () -> compare(jobs(ctx, list)));
        assertThrows(Fault.class, () -> compare(jobs(ctx, list.subList(0, 3))));
        assertThrows(Fault.class, () -> compare(experiment(2, 1)));
        var judged =
                ctx.jobs().stream()
                        .map(
                                d ->
                                        detail(
                                                ctx.suites().get(d.job().suiteId()),
                                                (int)
                                                        (d.job()
                                                                        .releaseId()
                                                                        .getLeastSignificantBits()
                                                                - 100),
                                                90,
                                                "LIVE",
                                                "judge",
                                                null))
                        .toList();
        assertTrue(
                compare(jobs(ctx, judged))
                        .development()
                        .getFirst()
                        .blockers()
                        .contains("运行凭据、计量或必测分数不足"));
    }

    private static Detail pricing(Detail d, long cost) {
        var rows =
                d.samples().stream()
                        .map(
                                sample -> {
                                    var t = sample.trace();
                                    return new Sample(
                                            new Trace(
                                                    t.id(),
                                                    "",
                                                    List.of(),
                                                    List.of(),
                                                    List.of(),
                                                    null,
                                                    null,
                                                    false,
                                                    t.latencyMs(),
                                                    t.tokens(),
                                                    cost,
                                                    t.status(),
                                                    t.runId()),
                                            sample.metrics());
                                })
                        .toList();
        return new Detail(d.job(), rows, EvalReports.summarize(rows, POLICY), List.of());
    }

    @Test
    void costAndLatencyWeightsChangeOnlyEligibleWinner() {
        var ctx = experiment(3, 2);
        for (int k = 0; k < 2; k++) {
            var s = suite(k + 1, 2);
            // A: 2,000 / 100. B: 1,200 / 100. C: 2,000 / 60.
            ctx = with(ctx, k * 3 + 1, pricing(detail(s, 1, 100, "LIVE", null, null), 600));
            ctx = with(ctx, k * 3 + 2, pricing(detail(s, 2, 60, "LIVE", null, null), 1000));
        }
        var cheap = new Input("COMPARE", .6, .3, .1, .12, 2);
        var fast = new Input("COMPARE", .6, .1, .3, .12, 2);
        var first = (Choice) MODULE.assess(cheap, ctx).detail();
        var second = (Choice) MODULE.assess(fast, ctx).detail();
        assertEquals(id(101), first.lockedRelease());
        assertEquals(id(102), second.lockedRelease());
        assertEquals(.12, first.holdout().finalist().gain(), 1e-8);
        assertEquals(.12, second.holdout().finalist().gain(), 1e-8);
        assertNull(compare(ctx).lockedRelease());
        var unpriced = with(ctx, 4, pricing(ctx.jobs().get(4), 0));
        assertFalse(MODULE.assess(cheap, unpriced).passed());
        var excess = with(ctx, 4, pricing(ctx.jobs().get(4), 500001));
        assertFalse(MODULE.assess(cheap, excess).passed());
    }

    @Test
    void rejectsInvalidCriteriaAndUnauthorizedActor() {
        var ctx = experiment(2, 2);
        for (var input :
                List.of(
                        new Input("COMPARE", Double.NaN, .2, .2, 0, 2),
                        new Input("COMPARE", 1, .1, .2, 0, 2),
                        new Input("COMPARE", .6, .2, .2, -1, 2),
                        new Input("COMPARE", .6, .2, .2, .1, 1),
                        new Input("APPLY", .6, .2, .2, 0, 2)))
            assertThrows(Fault.class, () -> MODULE.assess(input, ctx));
        var viewer = new Actor("lab", "app", "user", false, Set.of(), Set.of());
        var noAccess = new EvaluationContext(viewer, ctx.jobs(), ctx.suites(), ctx.releases());
        assertEquals(403, assertThrows(Fault.class, () -> compare(noAccess)).status);
    }
}
