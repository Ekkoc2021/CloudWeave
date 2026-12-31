package io.cloudweave.evaluation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.*;

class QualityLoopTest {
    private final UUID id = UUID.randomUUID();
    private final UUID alert = UUID.randomUUID();
    private final QualityLoop.Guard guard = new QualityLoop.Guard("telecom", id, true, true);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AlertCases cases = mock(AlertCases.class);
    private final Identities identities = mock(Identities.class);
    private final AlertMonitoring monitor = mock(AlertMonitoring.class);
    private final Actor actor = new Actor("telecom", "web", "staff", true, Set.of(), Set.of());

    @Test
    void catchesIndividualRegressionHiddenByOffsettingGainAndPreservesOldDefaults() {
        var before = Map.of("fiber", 1d, "invoice", 0d);
        var after = Map.of("fiber", 0d, "invoice", 1d);
        var spec = new AlertScoring.Spec(id, "task", .5, .5, 0, false);
        assertThat(AlertScoring.compare(spec, before, after).failed()).isEmpty();
        var result = AlertScoring.compare(spec, before, after, true);
        assertThat(result.current()).isEqualTo(result.baseline());
        assertThat(result.reasons()).containsExactly("CASE_THRESHOLD");
        assertThat(result.failed()).containsExactly("fiber");
        assertThat(AlertScoring.compare(spec, before, Map.of("fiber", .5, "invoice", .5), true)
                .failed()).isEmpty();
    }

    @Test
    void bindsScopesAndRejectsAmbiguousPolicies() {
        String prefix = "cw.evaluation.quality-loop";
        var cfg = new Binder(new MapConfigurationPropertySource(Map.of(
                prefix + ".enabled", "true", prefix + ".rules[0].rule", id.toString(),
                prefix + ".rules[0].project", "telecom", prefix + ".rules[0].per-question", "true")))
                .bind(prefix, QualityLoop.class).get();
        assertThat(cfg.perQuestion("telecom", id)).isTrue();
        assertThat(cfg.perQuestion("retail", id)).isFalse();
        assertThat(cfg.perQuestion("telecom", UUID.randomUUID())).isFalse();
        assertThat(cfg.drafts()).isEmpty();
        assertThatThrownBy(() -> new QualityLoop(true, List.of(guard, guard)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QualityLoop(true, null)).isInstanceOf(IllegalArgumentException.class);
    }

    private RegressionDrafts scanner(boolean active) {
        return new RegressionDrafts(new QualityLoop(active, List.of(guard)), db, identities, cases, monitor);
    }

    @Test
    void disabledDoesNoWork() {
        scanner(false).advance();
        verifyNoInteractions(db, identities, cases, monitor);
    }

    private void pending() {
        var owner = new ContinuousEvaluation.Grant("telecom", "web", "staff", null);
        var candidate = new RegressionDrafts.Candidate(alert, 7, owner);
        when(db.query(contains("skip locked"),
                org.mockito.ArgumentMatchers.<RowMapper<RegressionDrafts.Candidate>>any(),
                eq("telecom"), eq(id))).thenReturn(List.of(candidate)).thenReturn(List.of());
    }

    @Test
    void createsOneVersionedDraftUnderRefreshedIdentityAndNeverAutoApproves() {
        pending();
        when(identities.resolve("telecom", "web", "staff", null)).thenReturn(actor);
        var drafts = scanner(true);
        drafts.advance();
        drafts.advance();
        verify(cases).regression(actor, alert, new AlertCases.Version(7));
        verify(monitor).log(actor, alert, "AUTO_DRAFT", null);
        verifyNoMoreInteractions(cases, monitor);
    }

    @Test
    void identityDriftCannotCreateDraft() {
        pending();
        when(identities.resolve("telecom", "web", "staff", null))
                .thenReturn(new Actor("other", "web", "staff", true, Set.of(), Set.of()));
        assertThatThrownBy(scanner(true)::advance).isInstanceOf(Fault.class);
        verifyNoInteractions(cases, monitor);
    }
}
