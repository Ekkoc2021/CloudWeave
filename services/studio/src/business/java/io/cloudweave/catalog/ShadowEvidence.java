package io.cloudweave.catalog;

import io.cloudweave.assessment.AdmissionEvidence;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** Compare the uncommitted candidate against the active shadow inside Studio's publish transaction. */
@Component
class ShadowEvidence implements ReleasePolicy.Verifier {
    private final JdbcTemplate db;
    private final AdmissionEvidence admission;

    ShadowEvidence(JdbcTemplate db, AdmissionEvidence admission) {
        this.db = db;
        this.admission = admission;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void check(Actor actor, String shadow, UUID candidate, ReleasePolicy.Evidence evidence) {
        var stable = db.queryForList("""
                select target.active_id from cw_release proposed
                join cw_agent target using(project,agent_key)
                join cw_agent mirror on mirror.project=target.project and mirror.agent_key=?
                join cw_release tested on tested.id=mirror.active_id and tested.spec=proposed.spec
                  and tested.project=mirror.project and tested.agent_key=mirror.agent_key
                where proposed.project=? and proposed.id=? and tested.id=?
                """, UUID.class, shadow, actor.project(), candidate, evidence.release());
        // Exactly one row with a null active_id is the first deployment.
        if (stable.size() != 1) throw Fault.conflict("影子版本配置与候选不一致");
        admission.requirePass(actor, new AdmissionEvidence.Request(
                stable.getFirst(), evidence.plan(), evidence.baseline(), evidence.candidate(),
                evidence.suite(), evidence.release()));
    }
}
