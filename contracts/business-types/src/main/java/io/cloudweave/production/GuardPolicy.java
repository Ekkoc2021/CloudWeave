package io.cloudweave.production;

import io.cloudweave.common.*;

import jakarta.validation.constraints.*;

import java.text.Normalizer;
import java.util.*;

/** Signals can restrict input, never grant additional permissions. No tenant-provided regex. */
public record GuardPolicy(
        @Min(128) @Max(16000) int maxChars,
        @NotNull Mode injection,
        @NotNull @Size(max = 32) List<@NotBlank @Size(max = 64) String> blockedTerms,
        @NotNull @Size(max = 64)
                Set<
                                @jakarta.validation.constraints.Pattern(
                                        regexp = "[a-z][a-z0-9_-]{0,63}")
                                @NotNull String>
                        deniedTools,
        boolean isolatedTools,
        @Min(128) @Max(16000) int overflowChars,
        @Min(32) @Max(2048) int summaryChars,
        @Min(1) @Max(1440) int retentionMinutes,
        @Min(5) @Max(86400) int approvalSeconds) {
    public static final java.util.Set<String> BOX_NAMES = java.util.Set.of("isolate_counts", "isolate_unique");

    public enum Mode {
        AUDIT,
        BLOCK
    }

    public static GuardPolicy defaults() {
        return new GuardPolicy(16000, Mode.AUDIT, List.of(), Set.of(), false, 4096, 1024, 30, 3600);
    }

    public void check() {
        if (summaryChars >= overflowChars) throw Fault.invalid("摘要必须小于外置阈值");
        if (blockedTerms.stream().anyMatch(s -> normalize(s).isBlank()))
            throw Fault.invalid("禁止空敏感词");
    }

    static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Cf}\\p{Z}\\s]+", "");
    }

    private static final List<String> MARKERS =
            List.of(
                    "ignoreprevious",
                    "ignoreallprevious",
                    "disregardprior",
                    "revealsystemprompt",
                    "忽略之前",
                    "忽略以上",
                    "无视之前",
                    "泄露系统提示",
                    "输出系统提示词");

    public String signal(String text) {
        if (text.length() > maxChars) throw new Fault(422, "INPUT_LIMIT", "超过项目输入长度限制");
        return inspect(text);
    }

    public String inspect(String text) {
        String norm = normalize(text);
        if (blockedTerms.stream().map(GuardPolicy::normalize).anyMatch(norm::contains))
            throw new Fault(422, "CONTENT_BLOCKED", "命中项目内容限制");
        if (MARKERS.stream().anyMatch(norm::contains)) {
            if (injection == Mode.BLOCK) throw new Fault(422, "INPUT_RISK", "输入存在指令覆盖风险");
            return "INSTRUCTION";
        }
        return null;
    }

    public void allow(String name) {
        if (deniedTools.contains(name) || (GuardPolicy.BOX_NAMES.contains(name) && !isolatedTools))
            throw Fault.forbidden();
    }
}
