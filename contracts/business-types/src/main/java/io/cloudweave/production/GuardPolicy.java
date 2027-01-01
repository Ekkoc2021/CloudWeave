package io.cloudweave.production;

import jakarta.validation.constraints.*;

import java.util.*;

/** Project guard configuration persisted by the resource registry. */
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
    public static final Set<String> BOX_NAMES = Set.of("isolate_counts", "isolate_unique");

    public enum Mode {
        AUDIT,
        BLOCK
    }
}
