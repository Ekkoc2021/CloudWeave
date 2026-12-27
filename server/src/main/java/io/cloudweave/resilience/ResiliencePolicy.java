package io.cloudweave.resilience;

import io.cloudweave.common.Fault;

import jakarta.validation.constraints.*;

import java.util.*;

/** attempts includes the initial request, per provider. Zero threshold disables the breaker. */
public record ResiliencePolicy(
        @NotBlank @Size(max = 80) String name,
        @Min(1) @Max(3) int attempts,
        @Min(20) @Max(5000) int backoffMs,
        @Min(20) @Max(10000) int maxWaitMs,
        @Min(0) @Max(100) int threshold,
        @Min(1) @Max(3600) int cooldownSeconds,
        @NotNull Set<@NotNull Failure> retryOn,
        @NotNull @Size(max = 2) List<@NotBlank String> fallbacks,
        boolean keywordFallback) {
    public enum Failure {
        RATE_LIMIT,
        TIMEOUT,
        SERVER,
        CONNECTION,
        EMPTY
    }

    public void check() {
        if (backoffMs > maxWaitMs) throw Fault.invalid("初始等待时间不能超过最大等待时间");
        if (retryOn.isEmpty() && (attempts > 1 || threshold > 0 || !fallbacks.isEmpty()))
            throw Fault.invalid("请选择允许恢复的故障类型");
        if (new HashSet<>(fallbacks).size() != fallbacks.size()) throw Fault.invalid("备用版本重复");
    }
}
