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

    /** Internal namespaces cannot be supplied by a public Idempotency-Key. */
    public enum Purpose {
        NORMAL,
        SKILL_ASSESSMENT,
        EVALUATION,
        JUDGE;

        static Purpose resolve(String key) {
            if (key.startsWith("ev:")) return EVALUATION;
            if (key.startsWith("ej:")) return JUDGE;
            if (key.startsWith("qa:")) return SKILL_ASSESSMENT;
            return NORMAL;
        }
    }

    public record Task(
            Run run,
            String project,
            String client,
            String user,
            Input input,
            Instant due,
            Instant authUntil,
            Purpose purpose) {
        public boolean evaluation() {
            return purpose == Purpose.EVALUATION;
        }

        public boolean assessment() {
            return purpose != Purpose.NORMAL;
        }

        public Task(
                Run run,
                String project,
                String client,
                String user,
                Input input,
                Instant due,
                Instant authUntil,
                boolean assessment) {
            this(
                    run,
                    project,
                    client,
                    user,
                    input,
                    due,
                    authUntil,
                    assessment ? Purpose.SKILL_ASSESSMENT : Purpose.NORMAL);
        }

        public Task(
                Run run,
                String project,
                String client,
                String user,
                Input input,
                Instant due,
                Instant authUntil) {
            this(run, project, client, user, input, due, authUntil, false);
        }
    }

    public record Event(int seq, String kind, String data) {}
}
