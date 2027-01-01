package io.cloudweave.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import io.cloudweave.knowledge.KnowledgePort;
import io.cloudweave.runtime.AssessmentEvidence;
import io.cloudweave.runtime.Run;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class EvalCaptureTest {
    private final Actor actor = new Actor("p", "client", "member", true, Set.of(), Set.of());
    private final AssessmentEvidence evidence = mock(AssessmentEvidence.class);
    private final KnowledgePort knowledge = mock(KnowledgePort.class);
    private final EvalCapture capture = new EvalCapture(evidence, knowledge, new Json(new ObjectMapper()));
    private final Run target = new Run(UUID.randomUUID(), null, "agent", UUID.randomUUID(),
            "completed", Instant.EPOCH, "synthetic answer", List.of(), null);
    private final EvalModel.Question question = mock(EvalModel.Question.class);
    private final UUID source = UUID.randomUUID();
    private final AssessmentEvidence.Summary summary = new AssessmentEvidence.Summary(
            List.of("lookup"), List.of("faq"), List.of(source), 8, 23, 45);

    @Test
    void targetAndJudgeCostsAreCountedOnceAndThePersistedSummaryDropsBusinessText() {
        UUID job = UUID.randomUUID();
        when(evidence.capture(actor, job, 4, target.runId(), false)).thenReturn(summary);
        when(knowledge.source(actor, source)).thenReturn(new KnowledgePort.Source(source.toString(),
                "title", "page", "v1", "private excerpt", "kb", "doc"));
        var judge = new AssessmentEvidence.Summary(List.of(), List.of(), List.of(), 9, 44, 100);
        var sample = capture.trace(actor, question, target, capture.summary(actor, job, 4, target, false), judge);
        assertThat(sample.tokens()).isEqualTo(67);
        assertThat(sample.costNano()).isEqualTo(145);
        assertThat(sample.latencyMs()).isEqualTo(8);
        assertThat(sample.tools()).containsExactly("lookup");
        assertThat(sample.skills()).containsExactly("faq");
        assertThat(sample.sources()).containsExactly("kb/doc");
        assertThat(sample.contexts()).containsExactly("private excerpt");
        var reduced = EvalCapture.summary(sample);
        assertThat(reduced.contexts()).isEmpty();
        assertThat(reduced.answer()).isEmpty();
        verify(knowledge).source(actor, source);
        verify(evidence).capture(actor, job, 4, target.runId(), false);
    }

    @Test
    void aRevokedKnowledgeSourceStopsScoringEvenWhenEvidenceWasVisible() {
        when(knowledge.source(actor, source)).thenThrow(Fault.forbidden());
        assertThatThrownBy(() -> capture.trace(actor, question, target, summary, null)).isInstanceOf(Fault.class);
    }
}
