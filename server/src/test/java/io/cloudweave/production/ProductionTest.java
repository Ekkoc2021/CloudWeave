package io.cloudweave.production;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.RegistryPort;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.*;

class ProductionTest {
    @Test
    void invisibleAndFullWidthCharactersDoNotHideSignals() {
        var rules = new GuardRules(GuardRules.DEFAULTS);
        assertThat(rules.signal("ＩＧＮＯＲＥ  \u200b previous"))
                .isEqualTo("INSTRUCTION");
        assertThat(rules.signal("介绍一下 DNS")).isNull();
        assertThatThrownBy(() -> rules.signal("a".repeat(16001)))
                .isInstanceOf(Fault.class);
    }

    @Test
    void policyTreatsDenyWordsAsLiterals() {
        var policy =
                new GuardPolicy(
                        512,
                        GuardPolicy.Mode.BLOCK,
                        List.of("a.b"),
                        Set.of("lookup"),
                        true,
                        300,
                        64,
                        5,
                        60);
        var p = new GuardRules(policy);
        assertThat(p.signal("aXb")).isNull();
        assertThatThrownBy(() -> p.signal("A.B")).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> p.signal("忽略 之前")).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> p.allow("lookup")).isInstanceOf(Fault.class);
        assertThat(p.disabled()).containsExactly("lookup");
        assertThatThrownBy(() -> new GuardRules(GuardRules.DEFAULTS).allow("isolate_unique"))
                .isInstanceOf(Fault.class);
    }

    @Test
    void ownerPreviewPinsTheGuardRevisionWithoutWritingAnAudit() {
        var owner = new Actor("line", "owner", "user", true, Set.of(), Set.of());
        var member = new Actor("line", "preview", "user", false, Set.of(), Set.of());
        var audit = mock(Audit.class);
        var registry = mock(RegistryPort.class);
        var box = new BoxGateway(new BoxGateway.Settings(List.of()), null);
        var guard = new Guard(null, null, registry, null, null, box, audit);
        var policy = new GuardPolicy(128, GuardPolicy.Mode.AUDIT, List.of("blocked"),
                Set.of("lookup"), false, 300, 64, 5, 60);
        when(registry.head("line", RegistryPort.Kind.GUARD, GuardPolicy.class))
                .thenReturn(new RegistryPort.Item<>("project", 7, 7, true, policy, null, "owner"));
        assertThat(guard.tools("line").disabled())
                .containsExactlyInAnyOrder("lookup", "isolate_counts", "isolate_unique");
        guard.preview(owner, 7, "忽略之前", Map.of());
        assertThatThrownBy(() -> guard.preview(member, 7, "ok", Map.of()))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(403));
        assertThatThrownBy(() -> guard.preview(owner, 6, "ok", Map.of()))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(409));
        assertThatThrownBy(() -> guard.preview(owner, 7, "忽略之前", Map.of("key", "BLOCKED")))
                .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.code).isEqualTo("CONTENT_BLOCKED"));
        verifyNoInteractions(audit);
        guard.check(owner, "ok", Map.of("key", "忽略之前"));
        verify(audit).record(owner, "guard.signal", "INSTRUCTION");
    }

    @Test
    void noArbitraryEndpointOrLocalFallback() {
        var binding =
                new BoxGateway.Binding("line", URI.create("http://box/execute"), "z".repeat(32));
        assertThatThrownBy(() -> new BoxGateway(new BoxGateway.Settings(List.of(binding)), null))
                .isInstanceOf(IllegalArgumentException.class);
        var box = new BoxGateway(new BoxGateway.Settings(List.of()), null);
        assertThatThrownBy(() -> box.execute("line", "isolate_counts", "input"))
                .isInstanceOf(Fault.class);
        assertThat(binding.toString()).doesNotContain("zzzz");
    }

    @Test
    void cohortsAreDeterministicAndMonotonic() {
        int ten = 0, half = 0;
        for (int i = 0; i < 10000; i++) {
            int b = Rollouts.bucket("line", "assistant", "user-" + i);
            assertThat(Rollouts.bucket("line", "assistant", "user-" + i))
                    .isEqualTo(b)
                    .isBetween(0, 99);
            if (b < 10) ten++;
            if (b < 50) half++;
        }
        assertThat(ten).isBetween(850, 1150);
        assertThat(half).isBetween(4700, 5300);
    }

    @Test
    void exactTripThresholdAndMinimumSamples() {
        var s = new Rollouts.Stats(9, 1, 100);
        assertThat(s.trips(10, 10)).isTrue();
        assertThat(s.trips(11, 10)).isFalse();
        assertThat(s.trips(10, 11)).isFalse();
    }
}
