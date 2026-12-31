package io.cloudweave.identity;

import io.cloudweave.common.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@Service
class Delegations {
    record Grant(
            UUID id,
            String member,
            Rights rights,
            Instant expiresAt,
            boolean active,
            UUID taskRelease,
            UUID boundRun) {}

    record Ticket(UUID id, String token, Instant expiresAt) {
        @Override
        public String toString() {
            return "Ticket[redacted]";
        }
    }

    private final JdbcTemplate db;
    private final Json json;
    private final Audit audit;
    private final Identities identities;

    Delegations(JdbcTemplate db, Json json, Audit audit, Identities identities) {
        this.db = db;
        this.json = json;
        this.audit = audit;
        this.identities = identities;
    }

    @Transactional
    public Ticket issue(Actor a, Rights rights, int seconds, boolean singleRun) {
        if (!a.delegable()) throw Fault.forbidden();
        rights.check();
        if (rights.agents().size() != 1 || !a.rights().covers(rights)) throw Fault.forbidden();
        // Lock the parent scope through insertion so a concurrent offboarding cannot miss this row.
        if (db.queryForList(
                        "select member from cw_member where project=? and member=? and scope_id=?"
                            + " for share",
                        String.class,
                        a.project(),
                        a.user(),
                        scope(a))
                .isEmpty()) throw Fault.forbidden();
        identities.fresh(a);
        UUID release = null;
        if (singleRun) {
            release =
                    db
                            .queryForList(
                                    "select active_id from cw_agent where project=? and agent_key=?"
                                            + " and active_id is not null for share",
                                    UUID.class,
                                    a.project(),
                                    rights.agents().iterator().next())
                            .stream()
                            .findFirst()
                            .orElseThrow(Fault::missing);
        }
        var until = Instant.now().plusSeconds(seconds);
        if (until.isAfter(a.validUntil())) until = a.validUntil();
        var id = UUID.randomUUID();
        var secret = Credential.generate(true);
        db.update(
                """
insert into cw_delegation(id,project,member,parent_scope,rights,secret_hash,expires_at,task_release)
values(?,?,?,?,?::jsonb,?,?,?)
""",
                id,
                a.project(),
                a.user(),
                scope(a),
                json.write(rights),
                Credential.digest(secret),
                Timestamp.from(until),
                release);
        audit.record(a, "access.delegated", id + "/" + rights.agents().iterator().next());
        return new Ticket(id, secret, until);
    }

    private UUID scope(Actor a) {
        if (a.role() == MemberProfile.Role.OWNER) return null;
        if (!a.delegable()) throw Fault.forbidden();
        return UUID.fromString(a.client().substring(2));
    }

    List<Grant> list(Actor a) {
        return db.query(
                """
select d.*,d.revoked_at is null and d.expires_at>clock_timestamp() and d.parent_scope=m.scope_id as active
from cw_delegation d join cw_member m using(project,member)
where d.project=? and (? or d.parent_scope=?) order by d.created_at desc limit 100
""",
                (r, i) ->
                        new Grant(
                                r.getObject("id", UUID.class),
                                r.getString("member"),
                                json.read(r.getString("rights"), Rights.class),
                                r.getTimestamp("expires_at").toInstant(),
                                r.getBoolean("active"),
                                r.getObject("task_release", UUID.class),
                                r.getObject("bound_run", UUID.class)),
                a.project(),
                a.role() == MemberProfile.Role.OWNER,
                scope(a));
    }

    @Transactional
    public void revoke(Actor a, UUID id) {
        if (db.update(
                        """
update cw_delegation set revoked_at=clock_timestamp() where project=? and id=? and revoked_at is null
and (? or parent_scope=?)
""",
                        a.project(),
                        id,
                        a.role() == MemberProfile.Role.OWNER,
                        scope(a))
                != 1) throw Fault.missing();
        audit.record(a, "access.recalled", id.toString());
    }
}
