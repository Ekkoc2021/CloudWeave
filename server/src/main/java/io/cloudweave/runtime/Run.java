package io.cloudweave.runtime;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.cloudweave.common.Fault;

import jakarta.validation.constraints.*;

import java.time.Instant;
import java.util.*;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record Run(
        UUID runId,
        UUID conversationId,
        String agentKey,
        UUID releaseId,
        String status,
        Instant createdAt,
        String answer,
        List<Citation> citations,
        Fault.Problem error) {
    public boolean terminal() {
        return !status.equals("queued") && !status.equals("running");
    }

    public record Input(
            @NotBlank @Size(max = 16000) String message,
            UUID conversationId,
            @Size(max = 32)
                    Map<
                                    @Pattern(regexp = "[A-Za-z][A-Za-z0-9_]{0,47}") String,
                                    @NotNull @Size(max = 512) String>
                            inputs) {}

    public record Citation(String sourceId, String title, String locator, String indexVersion) {}

    public record Task(
            Run run,
            String project,
            String client,
            String user,
            Input input,
            Instant due,
            Instant authUntil) {}

    public record Event(int seq, String kind, String data) {}
}
