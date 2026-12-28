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
        @Min(250) @Max(5000) int shadowTimeoutMs,
        @jakarta.validation.Valid Archive archive,
        @jakarta.validation.Valid Personal personal) {
    public record Personal(
            @Min(1) @Max(64) int capacity,
            @Min(1) @Max(6) int topK,
            @Min(32) @Max(512) int tokens,
            @Min(1) @Max(365) int days,
            boolean preferences,
            @Min(1) @Max(8) Integer minTerms,
            @Min(1) @Max(364) Integer reviewDays,
            Boolean singlePreference) {}

    public enum Search {
        KEYWORD,
        HYBRID
    }

    public record Archive(
            @NotNull Search mode,
            @Min(1) @Max(4) int topK,
            @Min(32) @Max(512) int tokens,
            @Size(max = 86) String embeddingRef,
            boolean fallback,
            @DecimalMin("0.1") @DecimalMax("1.0") Double minSimilarity,
            @Min(1) @Max(8) Integer minTerms) {
        double threshold() {
            return minSimilarity == null ? 0.65 : minSimilarity;
        }
    }

    public enum Mode {
        WINDOW,
        STRUCTURED,
        SHADOW
    }

    public void check() {
        if (personal != null
                && personal.reviewDays() != null
                && personal.reviewDays() >= personal.days()) throw Fault.invalid("复核周期须短于记忆有效期");
        if (personal != null && mode == Mode.SHADOW) throw Fault.invalid("个人记忆不能与远端影子试验同时启用");
        if (personal != null
                && (personal.topK > personal.capacity
                        || personal.days > retentionDays
                        || personal.tokens > tokenBudget))
            throw Fault.invalid("个人记忆条数、期限或预算超过模板上限");
        if (archive != null) {
            if (archive.tokens > tokenBudget || archive.topK > archiveTurns)
                throw Fault.invalid("历史检索超过回看窗口或预算");
            if (archive.mode == Search.HYBRID) {
                if (archive.embeddingRef == null
                        || !archive.embeddingRef.matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}"))
                    throw Fault.invalid("混合检索须绑定向量模型版本");
            } else if (archive.embeddingRef != null
                    || archive.fallback
                    || archive.minSimilarity != null) throw Fault.invalid("词项检索不使用向量或降级");
        }
        if (!(warn < ready && ready < compact)) throw Fault.invalid("三档水位须严格递增");
        if (keepTurns > archiveTurns || summaryTokens + hotTokens >= tokenBudget)
            throw Fault.invalid("近期轮数或摘要与偏好预算超出范围");
        if (mode != Mode.WINDOW && summaryTokens < 32) throw Fault.invalid("结构化摘要最少预留 32 个 token");
        if (mode == Mode.WINDOW && (summaryTokens != 0 || hotTokens != 0 || anchorEvery != 0))
            throw Fault.invalid("纯窗口不使用摘要、偏好或目标提醒");
    }

    public void bind(int turns) {
        if (archive != null && archiveTurns <= turns) throw Fault.invalid("历史检索的回看轮数需大于近期窗口");
        if (archiveTurns < turns || keepTurns > turns)
            throw Fault.invalid("需满足保留轮数 ≤ 应用历史轮数 ≤ 回看轮数");
    }
}
