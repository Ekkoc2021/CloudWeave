package io.cloudweave.evaluation;

import io.cloudweave.assessment.PinnedJobs;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
record PinnedJobQuery(JdbcTemplate db) implements PinnedJobs {
    @Override
    public boolean owns(Actor actor, String key, UUID release) {
        return release != null && actor.admin() && Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from cw_eval_job where project=? and agent_key=? and release_id=?
                    and mode='LIVE' and client=? and actor=?)
                """, Boolean.class, actor.project(), Json.key(key), release, actor.client(), actor.user()));
    }
}
