package io.cloudweave.catalog;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

class ReleasePolicyTest {
    private static ReleasePolicy policy(boolean requireVersion, String gates, String canaries) {
        return new ReleasePolicy(requireVersion, gates, canaries, 20, 5, 10);
    }

    @Test
    void canaryLimitsAreServerOwnedAndScopedToTheTarget() {
        var a = owner("line-a");
        var b = owner("line-b");
        var policy = policy(false, "", "line-a/prod");
        assertThat(policy.canaryLimits(a, "prod"))
                .isEqualTo(new ReleasePolicy.CanaryLimits(20, 5, 10));
        assertThat(policy.canaryLimits(b, "prod")).isNull();
        policy.checkCanary(b, "prod", 1, 100, 99);
        policy.checkCanary(a, "other", 1, 100, 99);
        policy.checkCanary(a, "prod", 20, 5, 10);
        policy.checkCanary(a, "prod", 21, 4, 9);
        assertThatThrownBy(() -> policy.checkCanary(a, "prod", 19, 5, 10))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> policy.checkCanary(a, "prod", 20, 6, 10))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> policy.checkCanary(a, "prod", 20, 5, 11))
                .isInstanceOf(Fault.class);
    }

    @Test
    void invalidLimitsFailStartup() {
        assertThatThrownBy(() -> new ReleasePolicy.CanaryLimits(0, 5, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReleasePolicy.CanaryLimits(20, 101, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReleasePolicy.CanaryLimits(20, 5, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Actor owner(String project) {
        return new Actor(project, "test", "owner", true, Set.of(), Set.of());
    }

    @Test
    void compatibleOnlyOnLinearHistory() {
        var policy = policy(false, "", "");
        var a = owner("line-a");
        policy.checkVersion(a, "alpha", 2, true, null);
        policy.checkVersion(a, "alpha", 3, false, 3L);
        assertThatThrownBy(() -> policy.checkVersion(a, "alpha", 3, false, null))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> policy.checkVersion(a, "alpha", 3, false, 1L))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> policy.checkVersion(a, "alpha", 1, true, 0L))
                .isInstanceOf(Fault.class);
    }

    @Test
    void strictModeRequiresExplicitVersionEvenAtBootstrap() {
        var policy = policy(true, "", "");
        assertThatThrownBy(() -> policy.checkVersion(owner("line-a"), "alpha", 0, true, null))
                .isInstanceOf(Fault.class);
        policy.checkVersion(owner("line-a"), "alpha", 0, true, 0L);
    }

    @Test
    void gatesAreProjectScopedAndAutomaticallyStrict() {
        var policy = policy(false, "line-a/alpha=mirror,line-b/beta=alternative", "line-a/help");
        var a = owner("line-a");
        var b = owner("line-b");
        assertThat(policy.shadow(a, "alpha")).isEqualTo("mirror");
        assertThat(policy.shadow(b, "alpha")).isNull();
        assertThat(policy.shadow(b, "beta")).isEqualTo("alternative");
        assertThat(policy.requiresCanary(a, "help")).isTrue();
        assertThat(policy.requiresCanary(b, "help")).isFalse();
        assertThatThrownBy(() -> policy.checkVersion(a, "alpha", 0, true, null))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> policy.checkVersion(a, "help", 0, true, null))
                .isInstanceOf(Fault.class);
        policy.checkVersion(b, "help", 0, true, null);
    }

    @Test
    void invalidShadowBindingsFailStartup() {
        for (String value :
                new String[] {
                    "line-a/target=target",
                    "target=shadow",
                    "line-a/target=a,line-a/target=b",
                    "line-a/target=line-b/shadow",
                    "line-a/target="
                })
            assertThatThrownBy(() -> policy(false, value, "")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> policy(false, "", "line-a"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void evidenceRequiresAllFiveBindings() {
        var id = UUID.randomUUID();
        assertThat(new ReleasePolicy.Evidence(id, id, id, id, null).complete()).isFalse();
        assertThat(new ReleasePolicy.Evidence(id, id, id, id, id).complete()).isTrue();
    }
}
