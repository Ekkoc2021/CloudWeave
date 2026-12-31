package io.cloudweave.notification;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Access;
import io.cloudweave.identity.WorkspaceDirectory;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Recheck the recipient at dispatch. A revoked human grant must never fall back to a linked KEY.
 */
@Component
record RecipientGate(JdbcTemplate db, Access bootstrap, WorkspaceDirectory spaces) {

    boolean active(String project, String recipient) {
        try {
            spaces.requireEnabled(project);
            if (bootstrap.reserved(project, recipient)) return true;

            boolean account = recipient.startsWith("u.");
            String name = account ? recipient.substring(2) : recipient;
            var human =
                    db.query(
                            """
select a.super_admin from cw_account a
where a.username=? and (? or exists (
    select 1 from cw_space_grant g where g.project=? and g.review_member=a.username))
""",
                            (r, n) -> r.getBoolean("super_admin"),
                            name,
                            account,
                            project);
            if (!human.isEmpty()) {
                // This projection checks the same project, member status and bound rights as login.
                // No bearer or session ticket is ever created.
                return recipient.equals(
                        spaces.actor(
                                        name,
                                        human.getFirst(),
                                        project,
                                        "notification",
                                        Instant.now().plusSeconds(30))
                                .user());
            }

            return Boolean.TRUE.equals(
                    db.queryForObject(
                            """
select exists(select 1 from cw_member
where project=? and member=? and profile->>'enabled'='true'
  and (profile->>'channel'='ENTERPRISE' or valid_until>clock_timestamp()))
""",
                            Boolean.class,
                            project,
                            recipient));
        } catch (Fault denied) {
            if (denied.status >= 500 || denied.status == 429) throw denied;
            return false;
        }
    }
}
