package io.cloudweave.evaluation;

import io.cloudweave.assessment.AdmissionEvidence;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Only Evaluation may interpret a job, reviewer, experiment or comparison. */
@Component
class DeploymentEvidence implements AdmissionEvidence {
    private final ReleaseAdmission admission;

    DeploymentEvidence(ReleaseAdmission admission) {
        this.admission = admission;
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public void requirePass(Actor actor, Request evidence) {
        var result = admission.check(
                actor,
                new ReleaseAdmission.Request(evidence.plan(), evidence.baseline(),
                        evidence.candidate(), evidence.suite(), evidence.tested()),
                evidence.stable());
        if (!result.passed())
            throw Fault.conflict("评测准入未通过：" + String.join("，", result.blockers()));
    }
}
