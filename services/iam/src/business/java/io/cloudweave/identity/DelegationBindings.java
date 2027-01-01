package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** A command is idempotent only for the same grant, release and run. */
@Service
public class DelegationBindings {
    private final JdbcTemplate db;

    DelegationBindings(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional
    public void bind(Actor actor, UUID run, UUID release) {
        if (actor.channel() != MemberProfile.Channel.DELEGATED || run == null || release == null)
            throw Fault.forbidden();
        var id = UUID.fromString(actor.client().substring(2));
        // Offboarding obtains the parent row before the delegated credential.
        if (db.queryForList("""
                select member from cw_member where project=? and member=?
                and scope_id=(select parent_scope from cw_delegation where id=?) for share
                """, String.class, actor.project(), actor.user(), id).isEmpty())
            throw Fault.forbidden();
        int updated = db.update("""
                update cw_delegation set bound_run=case when task_release is null then null else ? end
                where project=? and member=? and id=? and revoked_at is null and expires_at>clock_timestamp()
                and (task_release is null or (task_release=? and (bound_run is null or bound_run=?)))
                """, run, actor.project(), actor.user(), id, release, run);
        if (updated != 1) throw Fault.conflict("任务授权已失效、已绑定或版本不一致");
    }

    @Transactional
    public void undo(String project, String client, String user, UUID run, UUID release) {
        if (client == null || !client.startsWith("d.") || run == null || release == null)
            throw Fault.forbidden();
        db.update("""
                update cw_delegation set bound_run=null where id=? and project=?
                and member=? and task_release=? and bound_run=?
                """, UUID.fromString(client.substring(2)), project, user, release, run);
    }
}
