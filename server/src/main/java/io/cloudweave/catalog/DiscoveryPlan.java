package io.cloudweave.catalog;

import io.cloudweave.common.Fault;

import jakarta.validation.constraints.*;

/** Absent plans preserve literal matching. Limits apply only to optional candidates. */
public record DiscoveryPlan(
        @NotNull Match skills,
        @NotNull Match tools,
        @NotBlank @Pattern(regexp = "[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}") String embeddingRef,
        @DecimalMin("0.01") @DecimalMax("1") double minScore,
        @Min(1) @Max(6) int skillTopK,
        @Min(1) @Max(6) int toolTopK,
        boolean keywordFallback,
        @Min(1) @Max(16) Integer batchSize) {
    public int batch() {
        return batchSize == null ? 1 : batchSize;
    }

    public enum Match {
        KEYWORD,
        VECTOR,
        HYBRID
    }

    void check(AgentSpec spec) {
        if (!Double.isFinite(minScore) || (skills == Match.KEYWORD && tools == Match.KEYWORD))
            throw Fault.invalid("请启用至少一种语义匹配并指定有效阈值");
        if (skills != Match.KEYWORD && !spec.routed()) throw Fault.invalid("语义技能匹配需要技能路由");
        if (tools != Match.KEYWORD
                && 1 + Math.max(1, spec.requiredTools().size()) > spec.limits().toolCalls())
            throw Fault.invalid("工具搜索和执行所需的调用次数不足");
        if (tools != Match.KEYWORD && toolTopK < spec.requiredTools().size())
            throw Fault.invalid("检索返回上限不能小于必调工具数量");
        if (tools != Match.KEYWORD && !spec.usesTools()) throw Fault.invalid("语义工具搜索需要工具清单");
    }
}
