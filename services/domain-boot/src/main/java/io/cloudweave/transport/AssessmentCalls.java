package io.cloudweave.transport;

import io.cloudweave.assessment.AdmissionEvidence;
import java.util.Set;
import java.util.UUID;

/** Closed, operation-specific payloads for the assessment boundary. */
public final class AssessmentCalls {
    private AssessmentCalls() {}

    public record Pinned(Subject subject, String key, UUID release) {}
    public record Admission(Subject subject, AdmissionEvidence.Request evidence) {}
    public record Verify(Subject subject, String key, UUID candidate) {}
    public record Candidate(Subject subject, String key) {}
    public record ProbeCount(Subject subject, UUID retry) {}
    public record Charges(Subject subject, Set<UUID> runs) {}
}
