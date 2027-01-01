package io.cloudweave.catalog;

import io.cloudweave.catalog.ReleasePolicyPort.Evidence;
import io.cloudweave.common.*;
import io.cloudweave.governance.ProjectRules;
import io.cloudweave.identity.*;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** All manual routing changes take the project lock before the agent row, as admission does. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class DeploymentGuard {
    public record State(long version, UUID active, boolean linear, boolean rolling) {}

    private final JdbcTemplate db;
    private final ProjectRules rules;
    private final Identities identities;
    private final ReleasePolicy policy;
    private final ObjectProvider<ReleasePolicy.Verifier> verifier;
    private final ObjectProvider<ReleasePolicy.Regression> regression;
    private final Audit audit;
    private final Json json;

    public DeploymentGuard(
            JdbcTemplate db,
            ProjectRules rules,
            Identities identities,
            ReleasePolicy policy,
            ObjectProvider<ReleasePolicy.Verifier> verifier,
            ObjectProvider<ReleasePolicy.Regression> regression,
            Audit audit,
            Json json) {
        this.db = db;
        this.rules = rules;
        this.identities = identities;
        this.policy = policy;
        this.verifier = verifier;
        this.regression = regression;
        this.audit = audit;
        this.json = json;
    }

    public State lock(Actor a, String key, Long expected) {
        a.manage();
        Json.key(key);
        rules.lock(a.project());
        identities.fresh(a);
        var state =
                db
                        .query(
                                """
select deployment_version,active_id,linear_release,
       exists(select from cw_rollout t where t.project=a.project and t.agent_key=a.agent_key
              and t.status='ACTIVE')
from cw_agent a where project=? and agent_key=? for update
""",
                                (r, n) ->
                                        new State(
                                                r.getLong(1),
                                                r.getObject(2, UUID.class),
                                                r.getBoolean(3),
                                                r.getBoolean(4)),
                                a.project(),
                                key)
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        policy.checkVersion(a, key, state.version(), state.linear(), expected);
        return state;
    }

    public void verifyEvidence(Actor a, String key, UUID id, Evidence evidence) {
        regression.getObject().verify(a, key, id);
        var shadow = policy.shadow(a, key);
        if (shadow == null) {
            if (evidence != null) throw Fault.invalid("当前应用未绑定影子应用，请勿附加未核验的评测证据");
            return;
        }
        if (evidence == null || !evidence.complete()) throw Fault.conflict("需提交完整的影子应用评测准入标识");
        verifier.getObject().check(a, shadow, id, evidence);
        audit.record(a, "agent.evaluation_verified", key + "/" + id + "/" + evidence.candidate());
    }

    void publish(Actor a, String key, State state, UUID id, Evidence evidence) {
        if (state.rolling()) throw Fault.conflict("灰度进行中，请先停止或通过灰度晋级");
        if (id.equals(state.active())) return;
        if (state.active() != null && policy.requiresCanary(a, key))
            throw Fault.conflict("该应用后续版本必须通过灰度晋级");
        verifyEvidence(a, key, id, evidence);
        activate(a, key, state, id, "agent.published", evidence);
    }

    void rollback(Actor a, String key, State state, UUID id) {
        if (state.rolling()) throw Fault.conflict("请先停止灰度，再回滚线上版本");
        // Carry forward the original proof for future rollbacks to this previously live release.
        var evidence =
                db.query(
                        """
select d.evidence from cw_deployment d
join cw_release r on r.id=d.release_id join cw_release current_release on current_release.id=?
where d.project=? and d.agent_key=? and d.release_id=?
  and r.revision < current_release.revision and (not ? or d.evidence is not null)
order by d.version desc limit 1
""",
                        (r, n) -> r.getString(1),
                        state.active(),
                        a.project(),
                        key,
                        id,
                        policy.shadow(a, key) != null);
        if (evidence.isEmpty()) throw Fault.conflict("只能回滚至曾上线且满足回退要求的更早版本");
        String original = evidence.getFirst();
        activate(
                a,
                key,
                state,
                id,
                "agent.rollback",
                original == null ? null : json.read(original, Evidence.class));
    }

    void promote(Actor a, String key, State state, UUID id, Evidence evidence) {
        if (!state.rolling()) throw Fault.conflict("没有可晋级的灰度");
        verifyEvidence(a, key, id, evidence);
        activate(a, key, state, id, "agent.promoted", evidence);
    }

    private void activate(
            Actor a, String key, State state, UUID id, String action, Evidence evidence) {
        if (db.update(
                        """
                        update cw_agent set active_id=?,deployment_version=deployment_version+1,
                            linear_release=linear_release and ?
                        where project=? and agent_key=? and deployment_version=?
                        """,
                        id,
                        "agent.published".equals(action),
                        a.project(),
                        key,
                        state.version())
                != 1) throw Fault.conflict("线上状态变化，请刷新后重试");
        db.update(
                """
insert into cw_deployment(project,agent_key,version,release_id,operation,actor,evidence)
values(?,?,?,?,?,?,?::jsonb)
""",
                a.project(),
                key,
                state.version() + 1,
                id,
                action,
                a.user(),
                evidence == null ? null : json.write(evidence));
        audit.record(a, action, key + "/" + id);
    }

    // START, WEIGHT, STOP and automatic TRIPPED have a separate rollout CAS.
    // All of them also invalidate ordinary publication requests created before this change.
    public void routeChanged(Actor a, String key, UUID stable) {
        if (db.update(
                        """
update cw_agent set deployment_version=deployment_version+1,linear_release=false
where project=? and agent_key=? and active_id=?
""",
                        a.project(),
                        key,
                        stable)
                != 1) throw Fault.conflict("灰度对应的线上版本已变更");
    }
}
