package io.cloudweave.production;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.*;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.*;

class ProductionTest {
    @Test
    void invisibleAndFullWidthCharactersDoNotHideSignals() {
        assertThat(GuardPolicy.defaults().signal("ＩＧＮＯＲＥ  \u200b previous"))
                .isEqualTo("INSTRUCTION");
        assertThat(GuardPolicy.defaults().signal("介绍一下 DNS")).isNull();
        assertThatThrownBy(() -> GuardPolicy.defaults().signal("a".repeat(16001)))
                .isInstanceOf(Fault.class);
    }

    @Test
    void policyTreatsDenyWordsAsLiterals() {
        var p =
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
        assertThat(p.signal("aXb")).isNull();
        assertThatThrownBy(() -> p.signal("A.B")).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> p.signal("忽略 之前")).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> p.allow("lookup")).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> GuardPolicy.defaults().allow("isolate_unique"))
                .isInstanceOf(Fault.class);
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
