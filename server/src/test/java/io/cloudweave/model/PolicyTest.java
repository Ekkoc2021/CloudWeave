package io.cloudweave.model;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.resilience.ResiliencePolicy;

import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.util.*;

class PolicyTest {
    @Test
    void onlyKnownRecoverableErrorsAreCandidates() {
        assertThat(
                        ProviderErrors.classify(new RuntimeException(new SocketTimeoutException()))
                                .reason())
                .isEqualTo(ResiliencePolicy.Failure.TIMEOUT);
        assertThat(ProviderErrors.classify(Fault.forbidden()).reason()).isNull();
        assertThat(ProviderErrors.classify(new IllegalArgumentException()).reason()).isNull();
    }

    @Test
    void retryAfterDoesNotOverflow() {
        assertThat(ProviderErrors.parseDelay("2")).isEqualTo(2000);
        assertThat(ProviderErrors.parseDelay("9223372036854775807")).isEqualTo(Long.MAX_VALUE);
        assertThat(ProviderErrors.parseDelay("invalid")).isZero();
    }

    @Test
    void rejectsInconsistentBackoffAndDuplicateFallbacks() {
        var failures = Set.of(ResiliencePolicy.Failure.SERVER);
        assertThatThrownBy(
                        () ->
                                new ResiliencePolicy(
                                                "x", 2, 500, 50, 2, 10, failures, List.of(), false)
                                        .check())
                .isInstanceOf(Fault.class);
        assertThatThrownBy(
                        () ->
                                new ResiliencePolicy(
                                                "x",
                                                2,
                                                20,
                                                100,
                                                2,
                                                10,
                                                failures,
                                                List.of("x@1", "x@1"),
                                                false)
                                        .check())
                .isInstanceOf(Fault.class);
    }
}
