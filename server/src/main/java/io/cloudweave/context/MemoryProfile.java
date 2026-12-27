package io.cloudweave.context;

import io.cloudweave.common.Fault;

import jakarta.validation.constraints.*;

/**
 * Budget covers recalled history only. Model input, evidence, tools and reply need separate space.
 */
public record MemoryProfile(
        @NotBlank @Size(max = 80) String name,
        @NotNull Mode mode,
        @Min(128) @Max(8192) int tokenBudget,
        @Min(1) @Max(48) int archiveTurns,
        @Min(0) @Max(10) int keepTurns,
        @Min(0) @Max(2048) int summaryTokens,
        @Min(0) @Max(512) int hotTokens,
        @Min(0) @Max(20) int anchorEvery,
        @Min(1) @Max(98) int warn,
        @Min(2) @Max(99) int ready,
        @Min(3) @Max(100) int compact,
        @Min(1) @Max(365) int retentionDays,
        @Min(250) @Max(5000) int shadowTimeoutMs) {
    public enum Mode {
        WINDOW,
        STRUCTURED,
        SHADOW
    }

    public void check() {
        if (!(warn < ready && ready < compact)) throw Fault.invalid("三档水位须严格递增");
        if (keepTurns > archiveTurns || summaryTokens + hotTokens >= tokenBudget)
            throw Fault.invalid("近期轮数或摘要与偏好预算超出范围");
        if (mode != Mode.WINDOW && summaryTokens < 32) throw Fault.invalid("结构化摘要最少预留 32 个 token");
        if (mode == Mode.WINDOW && (summaryTokens != 0 || hotTokens != 0 || anchorEvery != 0))
            throw Fault.invalid("纯窗口不使用摘要、偏好或目标提醒");
    }

    public void bind(int turns) {
        if (archiveTurns < turns || keepTurns > turns)
            throw Fault.invalid("需满足保留轮数 ≤ 应用历史轮数 ≤ 回看轮数");
    }
}
