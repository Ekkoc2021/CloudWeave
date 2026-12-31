package io.cloudweave.transport;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Identities;
import io.cloudweave.runtime.AssessmentEvidence;

import java.util.UUID;

/** No free-form event filters, project overrides or caller-supplied SQL. */
public record CaptureRequest(Subject subject, UUID job, int position, UUID run, boolean judge) {
    public static final String ACTION = "runtime.capture";

    public AssessmentEvidence.Summary resolve(Identities identities, AssessmentEvidence evidence) {
        if (subject == null || job == null || position < 0 || run == null)
            throw Fault.invalid("评测任务与运行标识不能为空");
        return evidence.capture(subject.resolve(identities), job, position, run, judge);
    }
}
