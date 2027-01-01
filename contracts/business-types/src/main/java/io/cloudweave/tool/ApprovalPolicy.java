package io.cloudweave.tool;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;

/** The public configuration payload is independent of the private ticket and vote representation. */
public interface ApprovalPolicy {
    enum Mode {
        AUTO,
        DENY,
        SINGLE,
        DUAL
    }

    record Rule(@NotBlank String tool, @NotNull Mode mode) {}

    record Change(
            @NotNull @PositiveOrZero Long expectedRevision,
            @Min(60) @Max(86400) int ttlSeconds,
            @NotNull @Size(max = 128) List<@NotNull @Valid Rule> rules) {}

    record Settings(long revision, int ttlSeconds, List<Rule> rules, List<String> available) {}

}
