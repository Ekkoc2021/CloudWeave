package io.cloudweave.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.evaluation.EvalModel.Policy;
import io.cloudweave.evaluation.EvalRecords.Suite;
import io.cloudweave.evaluation.RegressionRules.Rule;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

class RegressionGateTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final String KEY = "ticket";
    private static final AgentSpec CHAT =
            new AgentSpec(KEY, "", "fixture", AgentSpec.Mode.CHAT, null, 3, 0, 15,
                    List.of(), null, List.of());

    private static Suite suite(String... metrics) {
        return new Suite(UUID.randomUUID(), "sample", "sample", 1, List.of(),
                new Policy(.8, 1, .05, 3_000, 500_000, List.of(metrics)), NOW);
    }

    private static Actor actor(String client, String user) {
        return new Actor("test", client, user, true, Set.of(), Set.of());
    }

    @Test
    void evidenceExpiresAtTheBoundaryAndRejectsFutureCompletion() {
        Instant start = NOW.minusSeconds(60);
        assertThat(RegressionGate.fresh(start, NOW.plusSeconds(1), NOW)).isTrue();
        assertThat(RegressionGate.fresh(start, NOW, NOW)).isFalse();
        assertThat(RegressionGate.fresh(start, NOW.minusSeconds(1), NOW)).isFalse();
        assertThat(RegressionGate.fresh(NOW.plusSeconds(1), NOW.plusSeconds(61), NOW)).isFalse();
    }

    @Test
    void firstReleaseAndStableCanaryAreEligibleButAnotherActivationInvalidatesTheProof() {
        UUID first = UUID.randomUUID();
        UUID candidate = UUID.randomUUID();
        UUID changed = UUID.randomUUID();
        assertThat(RegressionGate.sameBaseline(null, null, candidate)).isTrue();
        assertThat(RegressionGate.sameBaseline(null, first, candidate)).isFalse();
        assertThat(RegressionGate.sameBaseline(first, first, candidate)).isTrue();
        assertThat(RegressionGate.sameBaseline(first, candidate, candidate)).isTrue();
        assertThat(RegressionGate.sameBaseline(first, changed, candidate)).isFalse();
    }

    @Test
    void ownershipRequiresBothClientEpochAndUser() {
        var rule = new Rule(1, true, "portal", "reviewer", UUID.randomUUID(), null, 60, null, null);
        assertThat(rule.owned(actor("portal", "reviewer"))).isTrue();
        assertThat(rule.owned(actor("rotated", "reviewer"))).isFalse();
        assertThat(rule.owned(actor("portal", "other"))).isFalse();
        assertThat(Rule.NONE.enabled()).isFalse();
    }

    @Test
    void onlineBindingsRespectJudgeAndReplayOnlyRequirements() {
        assertThat(RegressionGate.unsupported(CHAT, suite("memory"), KEY, null)).isNotBlank();
        assertThat(RegressionGate.unsupported(CHAT, suite("judge"), KEY, null)).isNotBlank();
        assertThat(RegressionGate.unsupported(CHAT, suite("judge"), KEY, KEY)).isNotBlank();
        assertThat(RegressionGate.unsupported(CHAT, suite("judge"), KEY, "other")).isNull();
        assertThat(RegressionGate.unsupported(CHAT, suite("execution"), KEY, null)).isNull();
    }
}
