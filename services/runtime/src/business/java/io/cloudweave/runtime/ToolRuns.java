package io.cloudweave.runtime;

import io.cloudweave.identity.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.Set;
import java.util.UUID;

@Service
record ToolRuns(JdbcTemplate db) implements ToolRunsPort {
    @Override
    public boolean submitted(Actor actor, String key, String idem) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from cw_run where project=? and client=? and actor=?
                        and agent_key=? and idem_key=?)
                """, Boolean.class, actor.project(), actor.client(), actor.user(), key, idem));
    }

    @Override
    public Set<UUID> active(String project, Set<UUID> ids) {
        if (ids.isEmpty()) return Set.of();
        if (ids.size() > 1000) throw new IllegalArgumentException("Run batch too large");
        return Set.copyOf(db.queryForList("""
                select id from cw_run where project=? and id=any(?) and status in ('queued','running')
                """, UUID.class, project, ids.toArray(UUID[]::new)));
    }
}
