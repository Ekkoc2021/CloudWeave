package io.cloudweave.evaluation;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.knowledge.KnowledgePort;
import io.cloudweave.knowledge.RagAnswer;
import io.cloudweave.runtime.AssessmentEvidence;
import io.cloudweave.runtime.Run;

import org.springframework.stereotype.Component;

import java.util.*;

/** Only accepts run IDs obtained from the checked internal job, never from a replay. */
@Component
record EvalCapture(AssessmentEvidence evidence, KnowledgePort knowledge, Json json) {

    String prompt(Question q, Run target, Rubric rubric) {
        // Never include the trace, tool payloads, credentials or personal memory in judge input.
        Map<String, Object> input =
                new LinkedHashMap<>(
                        Map.of(
                                "question",
                                q.message(),
                                "reference",
                                q.reference(),
                                "expected",
                                q.expected(),
                                "forbidden",
                                q.forbidden(),
                                "shouldAbstain",
                                q.abstain(),
                                "answer",
                                target.answer()));
        if (rubric != null)
            input.put("rubric", Map.of("instruction", rubric.instruction(), "role", rubric.role()));
        String message = json.write(input);
        if (message.length() > 16000) throw new Fault(422, "JUDGE_INPUT_TOO_LARGE", "裁判输入超过限制");
        return message;
    }

    AssessmentEvidence.Summary summary(Actor actor, UUID job, int position, Run run, boolean judge) {
        return evidence.capture(actor, job, position, run.runId(), judge);
    }

    Trace trace(Actor a, Question q, Run target, AssessmentEvidence.Summary targetEvidence,
                AssessmentEvidence.Summary judgeEvidence) {
        var sources = new ArrayList<String>();
        var contexts = new ArrayList<String>();
        for (UUID ref : targetEvidence.sources()) {
            var source = knowledge.source(a, ref);
            sources.add(source.kb() + "/" + source.documentKey());
            contexts.add(source.excerpt());
        }
        return new Trace(
                q.id(),
                target.answer() == null ? "" : target.answer(),
                sources,
                contexts,
                targetEvidence.tools(),
                targetEvidence.skills(),
                null,
                RagAnswer.refused(target.answer()),
                targetEvidence.latencyMs(),
                Math.addExact(targetEvidence.tokens(), judgeEvidence == null ? 0 : judgeEvidence.tokens()),
                Math.addExact(targetEvidence.costNano(), judgeEvidence == null ? 0 : judgeEvidence.costNano()),
                target.status(),
                target.runId());
    }

    // Keep identifiers, decisions and costs, not a second archive of business text.
    static Trace summary(Trace t) {
        return new Trace(
                t.id(),
                "",
                t.sources(),
                List.of(),
                t.tools(),
                t.skills(),
                null,
                t.abstained(),
                t.latencyMs(),
                t.tokens(),
                t.costNano(),
                t.status(),
                t.runId());
    }
}
