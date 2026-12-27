package io.cloudweave.knowledge;

import io.cloudweave.common.*;

import jakarta.validation.constraints.*;

import java.util.*;

/** Recall per channel, fused candidate window and final topK are independent budgets. */
public record RetrievalProfile(
        @NotBlank @Size(max = 80) String name,
        @NotNull Mode mode,
        @NotNull @Size(max = 4) List<@NotBlank String> additionalBases,
        @Min(1) @Max(100) int recallK,
        @Min(1) @Max(60) int candidateK,
        @DecimalMin("0.1") @DecimalMax("4") double vectorWeight,
        @DecimalMin("0") @DecimalMax("1") double minSimilarity,
        @DecimalMin("0") @DecimalMax("1") double minRerank,
        boolean rerankFallback,
        boolean headTail,
        @Min(0) @Max(1600) int summaryChars,
        @Min(0) @Max(300) int hotSeconds,
        EvidencePolicy evidence) {
    public enum Mode {
        KEYWORD,
        VECTOR,
        HYBRID,
        RERANK
    }

    public RetrievalProfile {
        additionalBases = additionalBases == null ? null : List.copyOf(additionalBases);
    }

    static RetrievalProfile legacy(double threshold) {
        return new RetrievalProfile(
                "默认混合", Mode.HYBRID, List.of(), 40, 40, 1, threshold, 0, false, false, 0, 0, null);
    }

    public void check() {
        additionalBases.forEach(Json::key);
        if (new HashSet<>(additionalBases).size() != additionalBases.size())
            throw Fault.invalid("额外知识库重复");
        if (candidateK > recallK) throw Fault.invalid("候选数不能大于单路召回数");
        if (summaryChars != 0 && summaryChars < 64) throw Fault.invalid("摘要长度为 0 或 64–1600");
        if (mode != Mode.RERANK && (minRerank != 0 || rerankFallback))
            throw Fault.invalid("仅重排模式支持重排分数门槛与回退");
        if (rerankFallback && minRerank > 0) throw Fault.invalid("设置精排分数门槛时禁止绕过评分");
    }

    public List<String> bases(String primary, int topK) {
        Json.key(primary);
        if (topK > candidateK || topK < 1) throw Fault.invalid("最终返回数须为正数且不得超过融合候选数");
        if (additionalBases.contains(primary)) throw Fault.invalid("主知识库不能重复添加");
        var result = new ArrayList<>(additionalBases);
        result.add(primary);
        return List.copyOf(result);
    }
}
