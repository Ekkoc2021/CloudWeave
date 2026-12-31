package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.operations.DutyLifecycle;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Login disable remains reversible. Departure is an audited terminal state covering personal
 * credentials across all projects. Neither display names nor matching login names prove ownership.
 */
@Service
class Offboarding {
    record Grant(String project, String role, boolean enabled, long version) {}

    record Key(
            String project,
            String member,
            String source,
            boolean enabled,
            int delegations,
            long version) {}

    record Impact(
            String username,
            String displayName,
            long version,
            boolean superAdmin,
            int sessions,
            int tickets,
            List<Grant> grants,
            List<Key> keys,
            List<Key> candidates,
            List<String> dutyProjects,
            String snapshot) {}

    record Confirm(String username, long version, String snapshot, String confirm, String reason) {
        String checkedReason() {
            if (!LoginPolicy.username(username).equals(confirm)) throw Fault.invalid("请准确输入离职账号");
            if (reason == null
                    || reason.strip().length() < 4
                    || reason.length() > 180
                    || reason.chars().anyMatch(Character::isISOControl))
                throw Fault.invalid("请输入 4–180 字的离职处置依据，不要填写凭据");
            return reason.strip();
        }

        void verify(Impact current) {
            if (version != current.version() || !current.snapshot().equals(snapshot))
                throw Fault.conflict("账号、身份或授权已发生变化，请重新预览后确认");
        }
    }

    private final JdbcTemplate db;
    private final LoginAccounts accounts;
    private final ObjectProvider<DutyLifecycle> duty;
    private final Json json;
    private final LoginPolicy policy;

    Offboarding(
            JdbcTemplate db,
            LoginAccounts accounts,
            ObjectProvider<DutyLifecycle> duty,
            Json json,
            LoginPolicy policy) {
        this.policy = policy;
        this.db = db;
        this.accounts = accounts;
        this.duty = duty;
        this.json = json;
    }

    Impact preview(String name) {
        var user = accounts.get(LoginPolicy.username(name));
        if (user.offboarded()) throw Fault.conflict("该账号已完成离职回收");
        if (user.superAdmin()) accounts.requireAnotherAdmin(name);
        var grants =
                db.query(
                        """
                        select project,role_key,enabled,version from cw_space_grant
                        where username=? order by project
                        """,
                        (r, n) ->
                                new Grant(
                                        r.getString(1),
                                        r.getString(2),
                                        r.getBoolean(3),
                                        r.getLong(4)),
                        name);
        // A legacy member may have no console grant. List but never infer a link.
        var rows =
                db.query(
                        """
select m.project,m.member,
    case when g.review_member=m.member then 'REVIEWER'
         when p.username is not null then 'VERIFIED' else 'UNVERIFIED' end,
    (m.profile->>'enabled')::boolean,
    (select count(*) from cw_delegation d
     where d.project=m.project and d.member=m.member and d.parent_scope=m.scope_id
     and d.revoked_at is null and d.expires_at>now()),m.version
from cw_member m
left join cw_space_grant g on g.project=m.project and g.username=m.member
left join cw_personal_key p on p.project=m.project and p.member=m.member
where m.member=? and m.profile->>'channel'='KEY' order by m.project
""",
                        (r, n) ->
                                new Key(
                                        r.getString(1),
                                        r.getString(2),
                                        r.getString(3),
                                        r.getBoolean(4),
                                        r.getInt(5),
                                        r.getLong(6)),
                        name);
        var keys = rows.stream().filter(k -> !k.source().equals("UNVERIFIED")).toList();
        var candidates = rows.stream().filter(k -> k.source().equals("UNVERIFIED")).toList();
        var sessions =
                db.queryForList(
                        """
select s.id::text from cw_login_session s where username=? and expires_at>now()
order by s.id
""",
                        String.class,
                        name);
        int tickets =
                db.queryForObject(
                        """
select count(*) from cw_console_ticket k join cw_login_session s on s.id=k.session_id
where s.username=? and s.expires_at>now()
""",
                        Integer.class,
                        name);
        var lifecycle = duty.getObject();
        var revisions = lifecycle.revisions(name).stream().sorted().toList();
        var affected = lifecycle.affected(name).stream().distinct().sorted().toList();
        String snapshot =
                Federation.digest(
                        json.write(
                                List.of(
                                        name,
                                        user.version(),
                                        grants,
                                        rows,
                                        sessions,
                                        tickets,
                                        affected,
                                        revisions)));
        return new Impact(
                name,
                user.displayName(),
                user.version(),
                user.superAdmin(),
                sessions.size(),
                tickets,
                grants,
                keys,
                candidates,
                affected,
                snapshot);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void execute(String actor, Confirm request) {
        if (actor.equals(request.username())) throw Fault.forbidden();
        String reason = request.checkedReason();
        lock(request.username());
        Impact current = preview(request.username());
        request.verify(current);
        retire(current, actor, reason);
    }

    /** Only the directory-owned record can select a user. A retry is a no-op. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean directory(String name) {
        lock(name);
        var account = accounts.get(name);
        if (!account.scim() || account.superAdmin()) throw Fault.forbidden();
        if (account.offboarded()) return false;
        retire(preview(name), "scim", "SCIM active=false");
        return true;
    }

    private void lock(String username) {
        // Conflicts with sign-in and explicit FOR SHARE candidate locks, but allows the
        // KEY SHARE taken by roster foreign keys while an in-flight handover finishes.
        if (db.queryForList(
                        "select username from cw_account where username=? for no key update",
                        String.class,
                        username)
                .isEmpty()) throw Fault.missing();
        // New sign-ins lock the account. Ticket issuance and ownership proofs lock the session.
        db.queryForList(
                "select id from cw_login_session where username=? order by id for update",
                UUID.class,
                username);
        db.queryForList(
                "select project from cw_space_grant where username=? order by project for update",
                String.class,
                username);
        db.queryForList(
                "select project from cw_member where member=? order by project for update",
                String.class,
                username);
    }

    private void retire(Impact impact, String actor, String reason) {
        String name = impact.username();
        WorkspaceDirectory.changed(
                db.update(
                        """
                        update cw_account set enabled=false, offboarded=true,version=version+1,
                        mfa_secret=null,mfa_step=null,
                        password_hash=case when password_hash is null then null else ? end
                        where username=? and version=? and not offboarded
                        """,
                        policy.retirementHash(),
                        name,
                        impact.version()));
        accounts.revoke(name);
        db.update(
                "update cw_space_grant set enabled=false,version=version+1 where username=? and"
                    + " enabled",
                name);
        for (Key key : impact.keys()) {
            WorkspaceDirectory.changed(
                    db.update(
                            """
                            update cw_member set retired=true,version=version+1,scope_id=?,
                            profile=jsonb_set(profile,'{enabled}','false'),secret_hash=null,
                            valid_until=null,modified_at=clock_timestamp()
                            where project=? and member=? and version=? and profile->>'channel'='KEY'
                            """,
                            UUID.randomUUID(),
                            key.project(),
                            key.member(),
                            key.version()));
            db.update(
                    """
                    update cw_delegation set revoked_at=clock_timestamp()
                    where project=? and member=? and revoked_at is null
                    """,
                    key.project(),
                    key.member());
        }
        duty.getObject().offboard(name);
        db.update(
                """
                insert into cw_offboarding(username,performed_by,reason,evidence)
                values(?,?,?,?::jsonb)
                """,
                name,
                actor,
                reason,
                json.write(impact));
    }
}
