package io.cloudweave.catalog;

import jakarta.validation.constraints.*;

/** Application budgets may narrow platform ceilings. Omitted fields preserve old releases. */
public record RunLimits(
        @Min(1) @Max(12000) Integer historyChars, @Min(1) @Max(4) Integer toolCalls) {
    public RunLimits {
        historyChars = historyChars == null ? 12000 : historyChars;
        toolCalls = toolCalls == null ? 4 : toolCalls;
    }
}
