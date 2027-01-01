package io.cloudweave.common;

import io.cloudweave.identity.Actor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public record IamAudit(JdbcTemplate db) implements Audit {
    public void record(Actor actor, String action, String target) {
        db.update(
                "insert into cw_audit(project,client,actor,action,target) values (?,?,?,?,?)",
                actor.project(),
                actor.client(),
                actor.user(),
                action,
                target);
    }
}
