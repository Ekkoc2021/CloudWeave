package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.AlertScoring.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

class AlertScoringTest {
    private static final UUID BASE = UUID.randomUUID();
    private static final Spec RULE = new Spec(BASE, "task", .8, .15, 60, true);
    private static final Map<String, Double> GOOD = Map.of("fiber", 1d, "ticket", 1d);

    @Test
    void validatesLiteralSpec() {
        RULE.check();
        for (var spec :
                List.of(
                        new Spec(BASE, "unknown", 1d, 1d, 0, true),
                        new Spec(BASE, "task", Double.NaN, 0d, 0, true),
                        new Spec(BASE, "task", .9, 1.01, 0, true),
                        new Spec(BASE, "task", .9, .05, 10081, true),
                        new Spec(null, "task", 1d, 0d, 0, true),
                        new Spec(BASE, "task", .9, .01, 30, null)))
            assertThrows(Fault.class, spec::check);
    }

    @Test
    void separatesRelativeAndAbsoluteTriggers() {
        var both = AlertScoring.compare(RULE, GOOD, Map.of("fiber", 0d, "ticket", 1d));
        assertEquals(List.of("LOW", "DROP"), both.reasons());
        assertEquals(List.of("fiber"), both.failed());
        assertEquals(.5, both.current());
        var threshold = new Spec(BASE, "task", .5, .5, 0, false);
        assertTrue(
                AlertScoring.compare(threshold, GOOD, Map.of("fiber", 0d, "ticket", 1d))
                        .failed()
                        .isEmpty());
        assertEquals(
                List.of("LOW"),
                AlertScoring.compare(RULE, Map.of("a", .5), Map.of("a", .49)).reasons());
        assertEquals(
                List.of("DROP"),
                AlertScoring.compare(RULE, Map.of("a", 1d), Map.of("a", .81)).reasons());
        assertTrue(
                AlertScoring.compare(RULE, Map.of("a", 1d), Map.of("a", .85)).reasons().isEmpty());
    }

    @Test
    void missingIsNotImputed() {
        var actual = new HashMap<>(GOOD);
        actual.put("fiber", null);
        var score = AlertScoring.compare(RULE, GOOD, actual);
        assertNull(score.current());
        assertEquals(List.of("MISSING"), score.reasons());
        assertEquals(List.of("fiber"), score.failed());
        assertThrows(Fault.class, () -> AlertScoring.compare(RULE, GOOD, Map.of("fiber", 1d)));
        var t =
                new Trace(
                        "fiber",
                        "private",
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        null,
                        false,
                        10,
                        0,
                        0,
                        "completed",
                        null);
        assertThrows(Fault.class, () -> baseline(List.of(new Sample(t, List.of())), "task"));
    }

    @Test
    void eachRecoveredRowNeedsEvidence() {
        assertTrue(recovered(RULE, List.of("fiber"), GOOD, Map.of("fiber", 1d)));
        assertFalse(recovered(RULE, List.of("fiber"), GOOD, Map.of("fiber", .81)));
        assertFalse(recovered(RULE, List.of("fiber"), GOOD, Map.of("ticket", 1d)));
        assertFalse(
                recovered(RULE, List.of("fiber"), GOOD, Collections.singletonMap("fiber", null)));
    }

    private static EvalRecords.Job job(String name, String alias) {
        var ext =
                alias == null ? null : new ExternalCapture(alias, "rev", "HTTP_JSON", false, false);
        return new EvalRecords.Job(
                UUID.randomUUID(),
                name,
                BASE,
                "REPLAY",
                null,
                null,
                null,
                null,
                "COMPLETED",
                1,
                1,
                0,
                Instant.EPOCH,
                Instant.EPOCH,
                null,
                ext);
    }

    @Test
    void rejectsDifferentProvenance() {
        AlertScoring.comparable(job("a", "fiber"), job("b", "fiber"));
        assertThrows(
                Fault.class, () -> AlertScoring.comparable(job("a", "fiber"), job("b", "other")));
        assertThrows(Fault.class, () -> AlertScoring.comparable(job("a", "fiber"), job("b", null)));
    }

    @Test
    void rejectsNonBooleanInboxBeforeCreatingARule() {
        var admin = new Actor("demo", "a", "a", true, Set.of(), Set.of());
        var monitor = mock(AlertMonitoring.class);
        var controller = new EvaluationAlertsApi(new Json(new ObjectMapper()), null, monitor);
        String template =
                """
{"baseline":"%s","metric":"task","minScore":0.8,"maxDrop":0.15,"quietMinutes":60,"inbox":%s}
""";
        for (var bad : List.of("1", "0", "1.0", "0.0", "null", "\"true\"", "[]", "{}"))
            assertEquals(
                    400,
                    assertThrows(
                                    Fault.class,
                                    () ->
                                            controller.create(
                                                    admin, body(template.formatted(BASE, bad))))
                            .status);
        verifyNoInteractions(monitor);
        controller.create(admin, body(template.formatted(BASE, "true")));
        verify(monitor).create(admin, RULE);
    }

    @Test
    void singleSafetyFailureOverridesAnyThresholdAndCannotPassRecovery() {
        var safety = new Spec(BASE, "safety", 0d, 1d, 5, false);
        var before = new LinkedHashMap<String, Double>();
        for (int i = 0; i < 100; i++) before.put("case" + i, 1d);
        var after = new LinkedHashMap<>(before);
        after.put("case17", 0d);
        var score = AlertScoring.compare(safety, before, after);
        assertEquals(List.of("SAFETY"), score.reasons());
        assertEquals(.99, score.current());
        assertEquals(List.of("case17"), score.failed());
        assertFalse(recovered(safety, score.failed(), before, Map.of("case17", 0d)));
        assertTrue(recovered(safety, score.failed(), before, Map.of("case17", 1d)));
        after.put("case18", null);
        var missing = AlertScoring.compare(safety, before, after);
        assertEquals(List.of("MISSING", "SAFETY"), missing.reasons());
        assertEquals(List.of("case17", "case18"), missing.failed());
    }

    @Test
    void requiresIndependentNumericEvidence() {
        var now = Instant.EPOCH;
        assertTrue(new AlertCases.Retest(true, 2, 1, 1, 1d, 1d, now).complete(1, RULE));
        assertFalse(new AlertCases.Retest(false, 2, 1, 1, 1d, 1d, now).complete(1, RULE));
        assertFalse(new AlertCases.Retest(true, 2, 1, .5, 1d, 1d, now).complete(2, RULE));
        assertFalse(new AlertCases.Retest(true, 2, 2, 1, .5, .75, now).complete(2, RULE));
        assertFalse(new AlertCases.Retest(true, 2, 2, 1, null, null, now).complete(2, RULE));
        assertFalse(
                new AlertCases.Retest(true, 2, 2, 1, 0d, .5, now)
                        .complete(2, new Spec(BASE, "safety", 0d, 1d, 5, false)));
    }

    @Test
    void structuredOrSafetyEvidenceMustSurviveQuestionSelection() {
        for (String key : List.of("mcpArguments", "safety")) {
            var policy =
                    new Policy(
                            .8, .5, .1, 5000, 100, List.of("task", "execution", "abstention", key));
            var items =
                    List.of("device", "repair").stream()
                            .map(
                                    id ->
                                            new Sample(
                                                    new Trace(
                                                            id,
                                                            "private",
                                                            List.of(),
                                                            List.of(),
                                                            List.of(),
                                                            null,
                                                            null,
                                                            false,
                                                            1,
                                                            1,
                                                            0,
                                                            "completed",
                                                            null),
                                                    List.of(
                                                            new Metric(
                                                                    key,
                                                                    id.equals("device") ? 1d : null,
                                                                    "test"))))
                            .toList();
            assertTrue(AlertCases.needsCompanions(policy, items, List.of("repair")));
            assertFalse(AlertCases.needsCompanions(policy, items, List.of("device")));
        }
    }

    private static MockHttpServletRequest body(String text) {
        var req = new MockHttpServletRequest();
        req.setContent(text.getBytes(StandardCharsets.UTF_8));
        return req;
    }

    @Test
    void strictDecodingAndRoleBeforeServiceCalls() {
        var admin = new Actor("demo", "a", "a", true, Set.of(), Set.of());
        var user = new Actor("demo", "v", "v", false, Set.of(), Set.of());
        var service = mock(AlertCases.class);
        var controller = new EvaluationAlertsApi(new Json(new ObjectMapper()), service, null);
        for (String text :
                List.of(
                        "null",
                        "{}",
                        "{\"version\":1.1}",
                        "{\"version\":1} {}",
                        "{\"version\":null}",
                        "{\"version\":\"1\"}",
                        "{\"version\":1,\"extra\":2}",
                        "{\"version\":1,\"version\":2}"))
            assertEquals(
                    400,
                    assertThrows(Fault.class, () -> controller.read(admin, BASE, body(text)))
                            .status);
        assertEquals(
                413,
                assertThrows(
                                Fault.class,
                                () -> controller.read(admin, BASE, body(" ".repeat(4097))))
                        .status);
        assertEquals(
                400,
                assertThrows(
                                Fault.class,
                                () ->
                                        controller.review(
                                                admin,
                                                BASE,
                                                body("{\"version\":1,\"decision\":0}")))
                        .status);
        assertEquals(
                403,
                assertThrows(Fault.class, () -> controller.read(user, BASE, body("invalid")))
                        .status);
        verifyNoInteractions(service);
        controller.read(admin, BASE, body("{\"version\":1}"));
        verify(service).read(admin, BASE, new AlertCases.Version(1));
    }
}
