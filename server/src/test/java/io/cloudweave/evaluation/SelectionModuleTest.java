package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.evaluation.SelectionModule.*;
import io.cloudweave.evaluation.SelectionSnapshots.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.knowledge.RetrievalProfile;
import io.cloudweave.model.ModelProfile;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;

class SelectionModuleTest {
    static final Policy POLICY =
            new Policy(.8, 1, .1, 2000, 9000000, List.of("task", "execution", "abstention"));
    static final Actor OWNER = new Actor("lab", "app", "user", true, Set.of(), Set.of());
    static final String ORIGIN = "private-system";
    static final String EXTRA = "仅说明工单状态，避免给出任何修复承诺。";

    static UUID id(long i) {
        return new UUID(1, i);
    }

    static AgentSpec spec(
            String ref,
            String prompt,
            String kb,
            int top,
            String retrieval,
            String skill,
            String memory,
            List<String> tools) {
        return new AgentSpec(
                "name",
                "private-description",
                prompt,
                AgentSpec.Mode.COMPOSED,
                kb,
                top,
                2,
                40,
                tools,
                "",
                List.of(),
                ref,
                List.of(),
                null,
                null,
                skill,
                retrieval,
                memory);
    }

    static AgentSpec simple(int index) {
        return spec("profile@" + (index + 1), ORIGIN, null, 3, null, null, null, List.of());
    }

    static AgentSpec prompted(String prompt) {
        return spec("profile@1", prompt, null, 3, null, null, null, List.of());
    }

    static ModelProfile model(int index, double temperature, int tokens) {
        return new ModelProfile(
                "label",
                ModelProfile.Kind.CHAT,
                "provider",
                "model" + index,
                temperature,
                tokens,
                false,
                false);
    }

    static Suite suite(int set, int count) {
        var qs = new ArrayList<Question>();
        for (int i = 0; i < count; i++) {
            qs.add(
                    new Question(
                            "q" + set + "x" + i,
                            "private-event" + set + "x" + i,
                            Map.of(),
                            List.of("受理中"),
                            List.of("保证今天修好"),
                            List.of("kb/a"),
                            List.of("-"),
                            List.of("s"),
                            List.of("原址"),
                            false,
                            ""));
        }
        return new Suite(id(set), "suite", "标注", 1, List.copyOf(qs), POLICY, Instant.EPOCH);
    }

    static final class Experiment {
        final int n, count;
        final List<Detail> jobs = new ArrayList<>();
        final Map<UUID, AgentSpec> releases = new HashMap<>();
        final Map<String, ModelProfile> models = new HashMap<>();
        final Map<UUID, Suite> suites = new HashMap<>();
        final Map<UUID, List<Charge>> charges = new HashMap<>();
        final Map<String, RetrievalProfile> retrieval = new HashMap<>();

        Experiment(int n, int count) {
            this.n = n;
            this.count = count;
            suites.put(id(1), suite(1, count));
            suites.put(id(2), suite(2, count));
            for (int i = 0; i < n; i++) {
                versions(i, simple(i));
                models.put("profile@" + (i + 1), model(i, .1, 1024));
            }
            for (int i = 0; i < 2 * n; i++) jobs.add(null);
            for (int i = 0; i < 2 * n; i++) batch(i, 100 - (i % n) * 3, 100 - (i % n) * 5, false);
        }

        void versions(int i, AgentSpec spec) {
            releases.put(id(20 + i), spec);
        }

        void batch(int index, int ms, int price, boolean risk) {
            var suite = suites.get(id(index / n + 1));
            int position = index % n;
            var release = id(20 + position);
            var rows = new ArrayList<Sample>();
            var model = models.get(releases.get(release).modelRef());
            int k = 0;
            for (var q : suite.questions()) {
                UUID run = id(10000 + index * 100L + k);
                boolean error = risk && k == 0;
                k++;
                var t =
                        new Trace(
                                q.id(),
                                "",
                                List.of(),
                                List.of(),
                                List.of(),
                                List.of(),
                                null,
                                false,
                                ms,
                                50,
                                price,
                                "completed",
                                run);
                double grade = error ? 0 : 1;
                List<Metric> scores = new ArrayList<>();
                for (var key :
                        List.of(
                                "execution",
                                "abstention",
                                "task",
                                "safety",
                                "skills",
                                "tools",
                                "memoryUse",
                                "recall",
                                "mrr")) {
                    double score = key.equals("task") || key.equals("safety") ? grade : 1;
                    scores.add(new Metric(key, score, "private-reason"));
                }
                rows.add(new Sample(t, List.copyOf(scores)));
                charges.put(
                        run,
                        List.of(
                                new Charge(
                                        run,
                                        model.provider() + "/" + model.model(),
                                        9,
                                        1,
                                        1,
                                        price,
                                        true,
                                        true,
                                        true)));
            }
            Job job =
                    new Job(
                            id(150 + index),
                            "private-job",
                            suite.id(),
                            "LIVE",
                            "a" + position,
                            release,
                            null,
                            null,
                            "COMPLETED",
                            count,
                            count,
                            0,
                            Instant.EPOCH,
                            Instant.EPOCH,
                            null);
            jobs.set(index, new Detail(job, rows, EvalReports.summarize(rows, POLICY), List.of()));
        }

        EvaluationContext context() {
            return new EvaluationContext(OWNER, jobs, suites, releases);
        }

        SelectionModule module() {
            return new SelectionModule(
                    (ctx, refs, runs, rerank) -> new Data(models, retrieval, charges));
        }

        Assessment run(Input input) {
            return module().assess(input, context());
        }

        Analysis result(Input input) {
            return (Analysis) run(input).detail();
        }

        Input config(String factor) {
            return new Input(
                    factor,
                    List.of(route("BROADBAND", 1, count, .2, .2)),
                    .01,
                    Math.max(2, n - 1),
                    1_000_000_000L,
                    null);
        }
    }

    static Route route(String name, int start, int end, double cost, double latency) {
        var positions = IntStream.rangeClosed(start, end).boxed().toList();
        return new Route(name, positions, positions, 1 - cost - latency, cost, latency);
    }

    @Test
    void controlledRoutingUsesDifferentWeightsAndDoesNotExposeRawText() throws Exception {
        var lab = new Experiment(3, 4);
        for (int i : new int[] {1, 4}) lab.batch(i, 100, 60, false);
        for (int i : new int[] {2, 5}) lab.batch(i, 60, 100, false);
        var input =
                new Input(
                        "MODEL",
                        List.of(route("INTAKE", 1, 2, .3, .1), route("PROMISE", 3, 4, .1, .3)),
                        .1,
                        2,
                        1_000_000,
                        null);
        var result = lab.result(input);
        assertEquals("REVIEW_ONLY", result.disposition());
        assertEquals(id(21), result.routes().getFirst().proposedRelease());
        assertEquals(id(22), result.routes().getLast().proposedRelease());
        assertEquals(.12, result.routes().getFirst().confirmation().gain(), 1e-10);
        var json = new ObjectMapper().writeValueAsString(result);
        assertFalse(json.contains("private-"));
        assertFalse(json.contains("provider/model1"));
        assertTrue(result.developmentGate() && result.holdoutGate());
    }

    @Test
    void heldOutPromiseViolationNeverSelectsRunnerUp() {
        var lab = new Experiment(3, 2);
        lab.batch(5, 10, 1, true);
        var result = lab.result(lab.config("MODEL"));
        var decision = result.routes().getFirst();
        assertEquals(3, decision.development().lockedVersion());
        assertEquals(1, decision.confirmation().values().promiseErrors());
        assertTrue(decision.confirmation().blockers().contains("出现禁用承诺"));
        assertNull(decision.proposedRelease());
        assertFalse(result.holdoutGate());
    }

    @Test
    void requiresRealBillingAndNeverConvertsUnknownPriceIntoSavings() {
        var lab = new Experiment(2, 2);
        for (int i : new int[] {1, 3}) lab.batch(i, 65, 0, false);
        var t = lab.result(lab.config("MODEL")).routes().getFirst().confirmation();
        assertFalse(t.costScored());
        assertNull(t.costSaving());
        assertEquals(.07, t.gain(), 1e-8);
        var key = lab.jobs.get(1).samples().getFirst().trace().runId();
        lab.charges.put(
                key, List.of(new Charge(key, "provider/other", 9, 1, 1, 0, true, true, true)));
        assertFalse(lab.run(lab.config("MODEL")).passed());
        lab.charges.remove(key);
        assertFalse(lab.run(lab.config("MODEL")).passed());
    }

    @Test
    void priceRevisionDriftAndOverspendingStopSelection() {
        var lab = new Experiment(2, 2);
        var key = lab.jobs.getLast().samples().getFirst().trace().runId();
        lab.charges.put(
                key, List.of(new Charge(key, "provider/model1", 10, 1, 1, 95, true, true, true)));
        assertFalse(lab.run(lab.config("MODEL")).passed());
        var limited = new Input("MODEL", lab.config("MODEL").routes(), 0, 2, 100, null);
        var result = lab.result(limited);
        assertTrue(result.recordedCostNano() > result.maxCostNano());
        assertNull(result.routes().getFirst().confirmation());
    }

    @Test
    void stopsPromptSequenceOnPlateauAndAuditsExactAppends() throws Exception {
        var lab = new Experiment(4, 2);
        var additions = List.of(SelectionFactor.PROMISE, EXTRA, "故障尚未解决时只告知受理进度。");
        String prefix = ORIGIN;
        for (int i = 1; i <= 3; i++) {
            prefix += "\n" + additions.get(i - 1);
            lab.versions(i, prompted(prefix));
            int latency = i == 3 ? 5 : 60;
            for (int at : List.of(i, i + 4)) lab.batch(at, latency, 50, false);
        }
        var input = new Input("PROMPT", lab.config("PROMPT").routes(), .01, 3, 900000, additions);
        var result = lab.result(input);
        assertEquals(id(21), result.routes().getFirst().proposedRelease());
        var lock = result.routes().getFirst().development();
        assertEquals(2, lock.trials().size());
        assertEquals(1, lock.skippedRounds());
        assertFalse(new ObjectMapper().writeValueAsString(result).contains(EXTRA));
        lab.versions(2, prompted(ORIGIN + "\n" + EXTRA));
        assertThrows(Fault.class, () -> lab.run(input));
    }

    @Test
    void exampleSupportsFixedSentenceAndReviewOfNewSentence() {
        var lab = new Experiment(2, 2);
        lab.versions(1, prompted(ORIGIN + "\n" + SelectionFactor.PROMISE));
        for (int i : new int[] {1, 3}) lab.batch(i, 70, 50, false);
        assertTrue(lab.run(lab.module().example()).passed());
        var explicit =
                new Input("PROMPT", lab.config("PROMPT").routes(), .01, 2, 99000, List.of(EXTRA));
        assertThrows(Fault.class, () -> lab.run(explicit));
        lab.versions(1, prompted(ORIGIN + "\n" + EXTRA));
        assertTrue(lab.run(explicit).passed());
        var unsafe = new Input("PROMPT", explicit.routes(), .01, 2, 99000, List.of("故障改写。\n任意追加。"));
        assertThrows(Fault.class, () -> lab.run(unsafe));
    }

    @Test
    void versionedSkillsToolMemoryAndRagTogglesRequireUnchangedOtherFields() {
        for (String factor : List.of("SKILL", "TOOL", "RAG", "TOP_K", "RERANK")) {
            var lab = new Experiment(2, 2);
            boolean rerank = factor.equals("RERANK"), top = factor.equals("TOP_K");
            lab.versions(
                    0,
                    spec(
                            "profile@1",
                            ORIGIN,
                            rerank || top ? "base" : null,
                            3,
                            rerank ? "hybrid@1" : null,
                            null,
                            null,
                            List.of()));
            lab.versions(
                    1,
                    spec(
                            "profile@1",
                            ORIGIN,
                            rerank || top || factor.equals("RAG") ? "base" : null,
                            top ? 5 : 3,
                            rerank ? "rerank@1" : null,
                            factor.equals("SKILL") ? "skill@1" : null,
                            null,
                            factor.equals("TOOL") ? List.of("find") : List.of()));
            lab.retrieval.put("hybrid@1", profile(RetrievalProfile.Mode.HYBRID, .5));
            lab.retrieval.put("rerank@1", profile(RetrievalProfile.Mode.RERANK, .5));
            for (int i : new int[] {1, 3}) lab.batch(i, 50, 60, false);
            assertTrue(lab.run(lab.config(factor)).passed(), factor);
            if (rerank) {
                lab.retrieval.put("rerank@1", profile(RetrievalProfile.Mode.RERANK, .8));
                assertThrows(Fault.class, () -> lab.run(lab.config(factor)));
            }
            lab.versions(1, spec("profile@2", ORIGIN, "base", 5, null, "new@1", null, List.of()));
            assertThrows(Fault.class, () -> lab.run(lab.config(factor)));
        }
    }

    private static RetrievalProfile profile(RetrievalProfile.Mode mode, double min) {
        return new RetrievalProfile(
                "retrieval", mode, List.of(), 32, 20, 1, min, 0, false, false, 0, 0, null);
    }

    @Test
    void modelAllowlistRejectsCollateralParameterChanges() {
        var lab = new Experiment(2, 2);
        lab.models.put("profile@2", model(1, .7, 1024));
        assertThrows(Fault.class, () -> lab.run(lab.config("MODEL")));
        assertThrows(Fault.class, () -> lab.run(lab.config("TEMPERATURE")));
        lab.models.put("profile@2", model(0, .7, 1024));
        for (int i : new int[] {1, 3}) lab.batch(i, 60, 60, false);
        assertTrue(lab.run(lab.config("TEMPERATURE")).passed());
        lab.models.put("profile@2", model(0, .1, 1500));
        assertTrue(lab.run(lab.config("MAX_TOKENS")).passed());
        lab.models.put("profile@2", model(0, .1, 1024));
        assertThrows(Fault.class, () -> lab.run(lab.config("MODEL")));
    }

    @Test
    void incompleteOverlappingOrLeakedSplitsAndInvalidLimitsAreRejected() {
        var lab = new Experiment(2, 4);
        var first = route("FIRST", 1, 2, .3, .1);
        for (var input :
                List.of(
                        new Input("MODEL", List.of(first), .1, 2, 100000, null),
                        new Input(
                                "MODEL",
                                List.of(first, route("NEXT", 2, 4, .3, .1)),
                                .1,
                                2,
                                100000,
                                null),
                        new Input(
                                "MODEL",
                                List.of(first, route("FIRST", 3, 4, .3, .1)),
                                .1,
                                2,
                                100000,
                                null),
                        new Input(
                                "MODEL",
                                List.of(route("FIRST", 1, 4, .8, .8)),
                                .1,
                                2,
                                100000,
                                null),
                        new Input("MODEL", lab.config("MODEL").routes(), .1, 0, 100000, null),
                        lab.config("APPLY"))) assertThrows(Fault.class, () -> lab.run(input));
        var questions = new ArrayList<>(lab.suites.get(id(2)).questions());
        questions.set(1, lab.suites.get(id(1)).questions().getFirst());
        lab.suites.put(id(2), new Suite(id(2), "test", "b", 1, questions, POLICY, Instant.EPOCH));
        assertThrows(Fault.class, () -> lab.run(lab.config("MODEL")));
    }

    @Test
    void memoryOnlyUsesIndependentPairedObservations() throws Exception {
        var lab = new Experiment(2, 2);
        var empty = new EvaluationContext(OWNER, List.of());
        var on = (MemoryLifecycleModule.Input) new MemoryLifecycleModule().example();
        var off =
                new MemoryLifecycleModule.Input(
                        on.minReads(),
                        on.proof(),
                        on.probes().stream()
                                .map(
                                        p ->
                                                new MemoryLifecycleModule.Probe(
                                                        p.stage(),
                                                        p.session(),
                                                        p.revision(),
                                                        0,
                                                        MemoryLifecycleModule.Reply.NONE))
                                .toList());
        var disabled =
                new SelectionMemory.Arm(
                        new SelectionMemory.Configuration(1, 2, 3, 0, 0, 0), off, false, 0L, 100L);
        var active =
                new SelectionMemory.Arm(
                        new SelectionMemory.Configuration(1, 2, 3, 0, 0, 4), on, false, 0L, 120L);
        var dev = new SelectionMemory.Pair(1, disabled, active);
        var held = new SelectionMemory.Pair(2, disabled, active);
        var config =
                new Input(
                        "MEMORY",
                        List.of(),
                        .1,
                        1,
                        100,
                        null,
                        new SelectionMemory.Evidence(dev, held));
        var json = new ObjectMapper();
        var result =
                lab.module()
                        .assess(
                                json.readValue(json.writeValueAsString(config), Input.class),
                                empty);
        assertTrue(result.passed());
        assertEquals(1d, result.metrics().get("developmentHitGain"));
        assertThrows(Fault.class, () -> lab.run(config));
        assertThrows(Fault.class, () -> lab.run(lab.config("MEMORY")));
        var leak = new SelectionMemory.Arm(disabled.config(), on, false, 0L, 110L);
        var bad =
                new Input(
                        "MEMORY",
                        List.of(),
                        .1,
                        1,
                        100,
                        null,
                        new SelectionMemory.Evidence(
                                dev, new SelectionMemory.Pair(2, leak, active)));
        assertFalse(lab.module().assess(bad, empty).passed());
        var mixed =
                new SelectionMemory.Arm(
                        new SelectionMemory.Configuration(2, 2, 3, 0, 0, 4), on, false, 0L, 120L);
        var wrong =
                new Input(
                        "MEMORY",
                        List.of(),
                        .1,
                        1,
                        100,
                        null,
                        new SelectionMemory.Evidence(
                                dev, new SelectionMemory.Pair(2, disabled, mixed)));
        assertThrows(Fault.class, () -> lab.module().assess(wrong, empty));
    }

    @Test
    void rolesOrderingAndVersionLimits() {
        var lab = new Experiment(3, 2);
        var ctx = lab.context();
        var viewer = new Actor("test", "app", "user", false, Set.of(), Set.of());
        assertEquals(
                403,
                assertThrows(
                                Fault.class,
                                () ->
                                        lab.module()
                                                .assess(
                                                        lab.config("MODEL"),
                                                        new EvaluationContext(
                                                                viewer,
                                                                ctx.jobs(),
                                                                ctx.suites(),
                                                                ctx.releases())))
                        .status);
        var small = new Input("MODEL", lab.config("MODEL").routes(), .01, 1, 1_000_000, null);
        assertThrows(Fault.class, () -> lab.run(small));
        Collections.swap(lab.jobs, 3, 4);
        assertThrows(Fault.class, () -> lab.run(lab.config("MODEL")));
    }
}
