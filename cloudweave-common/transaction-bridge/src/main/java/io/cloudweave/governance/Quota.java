package io.cloudweave.governance;

import io.cloudweave.common.Fault;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.Map;

/** Project-wide limits. Prices use integer nano-yuan per token (1000 = 1 yuan per million). */
public record Quota(
        @Min(1) @Max(10000) int qps,
        @Min(1) @Max(600000) int rpm,
        @Min(1) @Max(10000) int concurrent,
        @Min(1) @Max(1000000000) int tpm,
        @Min(0) @Max(100000000) long dailyCents,
        boolean allowDowngrade,
        @Min(1) @Max(10) int maxSteps,
        @Min(1) @Max(30) int consecutiveFailLimit,
        @Min(0) @Max(90) int idleSeconds,
        @Min(0) @Max(43200) int sessionMinutes,
        @Min(0) @Max(256) int minAnswerChars,
        @Min(0) @Max(4096) int lowOutputTokens,
        @Min(1) @Max(100) int alertPercent,
        @Min(1) @Max(120000) int p99Ms,
        @NotNull @Size(max = 128)
                Map<
                                @Pattern(regexp = "[a-z][a-z0-9._-]{0,63}/[a-zA-Z0-9._:/-]{1,128}")
                                String,
                                @Valid @NotNull Rate>
                        prices,
        QuotaWindows.Mode windowMode) {
    /** Old versions inherit the deployment reader. */
    public Quota(
            int qps,
            int rpm,
            int concurrent,
            int tpm,
            long dailyCents,
            boolean allowDowngrade,
            int maxSteps,
            int consecutiveFailLimit,
            int idleSeconds,
            int sessionMinutes,
            int minAnswerChars,
            int lowOutputTokens,
            int alertPercent,
            int p99Ms,
            Map<String, Rate> prices) {
        this(
                qps,
                rpm,
                concurrent,
                tpm,
                dailyCents,
                allowDowngrade,
                maxSteps,
                consecutiveFailLimit,
                idleSeconds,
                sessionMinutes,
                minAnswerChars,
                lowOutputTokens,
                alertPercent,
                p99Ms,
                prices,
                null);
    }

    public record Rate(@Min(1) @Max(10000000) long input, @Min(0) @Max(10000000) long output) {
        public long cost(int in, int out) {
            return Math.addExact(Math.multiplyExact(input, in), Math.multiplyExact(output, out));
        }
    }

    public static Quota defaults() {
        return new Quota(
                100, 3000, 12, 5000000, 0, false, 10, 30, 0, 0, 0, 0, 80, 10000, Map.of(), null);
    }

    public void check() {
        if (rpm < qps) throw Fault.invalid("每分钟上限不能低于每秒上限");
        if (dailyCents > 0 && prices.isEmpty()) throw Fault.invalid("启用日限额须配置模型费率");
    }

    public long dailyNano() {
        return dailyCents * 10000000L;
    }
}
