package io.cloudweave.evaluation;

import io.cloudweave.assessment.AdmissionEvidence;
import io.cloudweave.assessment.UsageEvidence;
import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.registry.RegistryPort;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AssessmentBoundaryTest {
    private final Actor owner = new Actor("metro", "console", "owner", true, Set.of(), Set.of());
    private final AdmissionEvidence.Request evidence = new AdmissionEvidence.Request(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID());

    @Test
    void changingStableVersionInvalidatesAnOtherwiseMatchingJob() {
        var service = mock(EvaluationService.class);
        var plans = mock(ContinuousEvaluation.class);
        var plan = mock(ContinuousEvaluation.Row.class);
        when(plan.creator()).thenReturn(new ContinuousEvaluation.Grant(
                owner.project(), owner.client(), owner.user(), null));
        when(plans.snapshot(evidence.plan(), owner.project())).thenReturn(plan);
        var baseline = mock(EvalRecords.Job.class);
        when(baseline.releaseId()).thenReturn(UUID.randomUUID());
        when(service.detail(owner, evidence.baseline())).thenReturn(
                new EvalRecords.Detail(baseline, List.of(), null, List.of()));
        var gate = new DeploymentEvidence(new ReleaseAdmission(service, plans,
                mock(CatalogPort.class), mock(Identities.class), 3, 24));
        var conflict = assertThrows(Fault.class, () -> gate.requirePass(owner, evidence));
        assertEquals(409, conflict.status);
        verify(service, never()).detail(owner, evidence.candidate());
    }

    @Test
    void gateUsesOnlyRecomputedVerdictAndForwardsLockedVersion() {
        var check = mock(ReleaseAdmission.class);
        var expected = new ReleaseAdmission.Request(evidence.plan(), evidence.baseline(), evidence.candidate(),
                evidence.suite(), evidence.tested());
        when(check.check(owner, expected, evidence.stable()))
                .thenReturn(new ReleaseAdmission.Verdict(false, List.of("基线变化"), 0, 3, 24, Instant.now()))
                .thenReturn(new ReleaseAdmission.Verdict(true, List.of(), 3, 3, 24, Instant.now()));
        var gate = new DeploymentEvidence(check);
        assertThrows(Fault.class, () -> gate.requirePass(owner, evidence));
        assertDoesNotThrow(() -> gate.requirePass(owner, evidence));
        verify(check, times(2)).check(owner, expected, evidence.stable());
    }

    @Test
    void unpublishedEvidenceIsScopedToAnExactAdministratorAndRelease() {
        var db = mock(JdbcTemplate.class);
        var pins = new PinnedJobQuery(db);
        var member = new Actor(owner.project(), owner.client(), "member", false, Set.of("line"), Set.of());
        assertFalse(pins.owns(member, "line", evidence.tested()));
        assertFalse(pins.owns(owner, "line", null));
        verifyNoInteractions(db);
        when(db.queryForObject(contains("mode='LIVE'"), eq(Boolean.class), eq(owner.project()), eq("line"),
                eq(evidence.tested()), eq(owner.client()), eq(owner.user()))).thenReturn(true);
        assertTrue(pins.owns(owner, "line", evidence.tested()));
        assertFalse(pins.owns(owner, "line", evidence.stable()));
    }

    @Test
    void signedRemoteVerificationDoesNotReacquireThePublishingLock() {
        var rules = mock(RegressionRules.class);
        when(rules.current(owner, "line")).thenReturn(RegressionRules.Rule.NONE);
        var gate = new RegressionGate(null, null, rules, null, null, null);
        gate.verifyLocked(owner, "line", evidence.tested());
        verify(rules, never()).lock(owner);
        gate.verify(owner, "line", evidence.tested());
        verify(rules).lock(owner);
    }

    @Test
    void competingPublicationIsRejectedWithoutWaiting() {
        var db = mock(JdbcTemplate.class);
        when(db.queryForObject(contains("pg_try_advisory_xact_lock"), eq(Boolean.class), eq(owner.project())))
                .thenReturn(false, true);
        assertEquals(409, assertThrows(Fault.class, () -> RegressionRules.lock(db, owner)).status);
        assertDoesNotThrow(() -> RegressionRules.lock(db, owner));
    }

    @Test
    void pricingIsBoundedAndRejectsAnUnrequestedRun() {
        var registry = mock(RegistryPort.class);
        var context = new EvaluationContext(owner, List.of());
        var batches = new ArrayList<Integer>();
        var requested = new LinkedHashSet<UUID>();
        IntStream.range(0, UsageEvidence.MAX_BATCH * 2 + 1).forEach(i -> requested.add(UUID.randomUUID()));
        UsageEvidence client = (actor, ids) -> {
            assertEquals(owner, actor);
            batches.add(ids.size());
            return ids.stream().map(id -> new UsageEvidence.Charge(
                    id, "chat", 1, 3, 4, 5, true, true, true)).toList();
        };
        var source = new CatalogSelectionSnapshots(registry, client);
        assertEquals(requested, source.read(context, List.of(), requested, false).charges().keySet());
        assertEquals(List.of(256, 256, 1), batches);
        var dirty = new CatalogSelectionSnapshots(registry,
                (actor, ids) -> client.read(actor, Set.of(UUID.randomUUID())));
        assertThrows(IllegalStateException.class, () -> dirty.read(context, List.of(), requested, false));
    }
}
