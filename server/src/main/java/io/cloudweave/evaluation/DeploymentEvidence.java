package io.cloudweave.evaluation;

import io.cloudweave.catalog.ReleasePolicy;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * LIVE jobs target active versions. Bind their verdict to an equivalent staged release without
 * briefly putting the production candidate online to collect evidence.
 */
@Component
class DeploymentEvidence implements ReleasePolicy.Verifier {
    private final JdbcTemplate db;
    private final ReleaseAdmission admission;

    DeploymentEvidence(JdbcTemplate db, ReleaseAdmission admission) {
        this.db = db;
        this.admission = admission;
    }

    @Override
    public void check(Actor actor, String shadow, UUID candidate, ReleasePolicy.Evidence evidence) {
        // The project lock prevents production/shadow switches during this transaction.
        // A subsequent upgrade must compare the current production release with its candidate.
        boolean matches =
                Boolean.TRUE.equals(
                        db.queryForObject(
                                """
select exists (
    select from cw_release proposed
    join cw_agent target using(project,agent_key)
    join cw_agent mirror on mirror.project=target.project and mirror.agent_key=?
    join cw_release tested on tested.id=mirror.active_id and tested.spec=proposed.spec
    where proposed.project=? and proposed.id=? and tested.id=?
    and (target.active_id is null or exists(
        select from cw_eval_job baseline where baseline.id=? and baseline.project=target.project
            and baseline.release_id=target.active_id
    ))
)
""",
                                Boolean.class,
                                shadow,
                                actor.project(),
                                candidate,
                                evidence.release(),
                                evidence.baseline()));
        if (!matches) throw Fault.conflict("影子版本配置与候选不一致，或基线未绑定当前线上版本");
        var result =
                admission.check(
                        actor,
                        new ReleaseAdmission.Request(
                                evidence.plan(),
                                evidence.baseline(),
                                evidence.candidate(),
                                evidence.suite(),
                                evidence.release()));
        if (!result.passed())
            throw Fault.conflict("评测准入未通过：" + String.join("，", result.blockers()));
    }
}
