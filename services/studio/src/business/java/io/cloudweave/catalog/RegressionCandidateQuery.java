package io.cloudweave.catalog;

import io.cloudweave.assessment.CandidateDirectory;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Read-only. Never wait on the caller's publish lock during a remote recheck. */
@Component
record RegressionCandidateQuery(JdbcTemplate db) implements CandidateDirectory {
    @Override
    public State state(Actor actor, String key) {
        actor.manage();
        return db.query("""
                select a.revision, a.deployment_version, a.active_id, r.id,
                       exists(select from cw_rollout t where t.project=a.project
                              and t.agent_key=a.agent_key and t.status='ACTIVE')
                from cw_agent a left join cw_release r on r.project=a.project and r.agent_key=a.agent_key
                  and r.revision=a.revision and r.spec=a.draft
                where a.project=? and a.agent_key=?
                """, (row, n) -> new State(row.getLong(1), row.getLong(2),
                        row.getObject(3, UUID.class), row.getObject(4, UUID.class), row.getBoolean(5)),
                actor.project(), Json.key(key)).stream().findFirst().orElseThrow(Fault::missing);
    }
}
