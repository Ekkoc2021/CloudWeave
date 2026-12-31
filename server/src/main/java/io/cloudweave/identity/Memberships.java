package io.cloudweave.identity;

import io.cloudweave.common.*;
import io.cloudweave.identity.MemberProfile.*;
import io.cloudweave.tool.ToolCatalog;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
class Memberships {
    record Issued(String token, Instant expiresAt, long version) {
        @Override
        public String toString() {
            return "Issued[redacted]";
        }
    }

    private final JdbcTemplate db;
    private final Json json;
    private final Audit audit;
    private final MemberDirectory members;
    private final ToolCatalog tools;

    Memberships(
            JdbcTemplate db, Json json, Audit audit, MemberDirectory members, ToolCatalog tools) {
        this.db = db;
        this.json = json;
        this.audit = audit;
        this.members = members;
        this.tools = tools;
    }

    List<MemberDirectory.Member> list(Actor actor) {
        actor.own();
        return members.list(actor.project());
    }

    void validateTargets(Actor actor, Rights rights) {
        var allowed = new java.util.HashSet<>(tools.allowed(actor));
        // This grant is consumed only by workflow effects, never exposed as an MCP schema.
        allowed.add("export_report");
        allowed.add("dispatch_ticket");
        for (var item : rights.objects()) {
            String[] pair = item.split("/");
            if (pair[0].equals("export_report")
                    || io.cloudweave.production.BoxGateway.NAMES.contains(pair[0]))
                Json.key(pair[1]);
        }
        if (rights.objects().stream().anyMatch(s -> !allowed.contains(s.split("/")[0])))
            throw Fault.invalid("工具未在本项目登记");
        boolean missing =
                Boolean.TRUE.equals(
                        db.queryForObject(
                                """
select exists (
select 1 from jsonb_array_elements_text(?::jsonb) a where not exists (
select 1 from cw_agent where project=? and agent_key=a.value and active_id is not null)
union all
select 1 from jsonb_array_elements_text(?::jsonb) d where not exists (
select 1 from cw_chunk where project=? and active and kb=split_part(d.value,'/',1)
and document_key=split_part(d.value,'/',2)))
""",
                                Boolean.class,
                                json.write(rights.agents()),
                                actor.project(),
                                json.write(rights.documents()),
                                actor.project()));
        if (missing) throw Fault.invalid("请核对本项目已发布的应用和已入库的文档标识");
    }

    @Transactional
    public MemberDirectory.Member save(
            Actor actor, String member, long version, MemberProfile profile) {
        actor.own();
        Json.key(member);
        if (member.startsWith("u.") && version == 0) throw Fault.invalid("u. 前缀保留给平台账号");
        profile.check();
        if (profile.enabled()) validateTargets(actor, profile.rights());
        try {
            int changed =
                    version == 0
                            ? db.update(
                                    """
insert into cw_member(project,member,version,scope_id,profile) values(?,?,1,?,?::jsonb)
""",
                                    actor.project(),
                                    member,
                                    UUID.randomUUID(),
                                    json.write(profile))
                            : db.update(
                                    """
update cw_member m set version=version+1,scope_id=?,profile=?::jsonb,secret_hash=null,valid_until=null,modified_at=clock_timestamp()
where project=? and member=? and version=? and not retired
and (? or (not exists(select 1 from cw_personal_key p where p.project=m.project and p.member=m.member)
and not exists(select 1 from cw_space_grant g where g.project=m.project and g.review_member=m.member)))
""",
                                    UUID.randomUUID(),
                                    json.write(profile),
                                    actor.project(),
                                    member,
                                    version,
                                    profile.channel() == Channel.KEY);
            verify(changed);
        } catch (DuplicateKeyException e) {
            throw Fault.conflict("成员或企业身份映射已存在");
        }
        audit.record(
                actor,
                profile.enabled() ? "access.saved" : "access.disabled",
                member + "@" + (version + 1));
        return members.get(actor.project(), member);
    }

    @Transactional
    public Issued rotate(Actor actor, String member, long version, int days) {
        actor.own();
        var m = members.get(actor.project(), member);
        if (!m.profile().enabled() || m.profile().channel() != Channel.KEY)
            throw Fault.invalid("仅可为已启用的密钥成员签发");
        var token = Credential.generate(false);
        var expiry =
                Instant.now()
                        .plus(Duration.ofDays(days))
                        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        verify(
                db.update(
                        """
update cw_member set version=version+1,scope_id=?,secret_hash=?,valid_until=?,modified_at=clock_timestamp()
where project=? and member=? and version=? and not retired
""",
                        UUID.randomUUID(),
                        Credential.digest(token),
                        Timestamp.from(expiry),
                        actor.project(),
                        member,
                        version));
        audit.record(actor, "access.rotated", member + "@" + (version + 1));
        return new Issued(token, expiry, version + 1);
    }

    @Transactional
    public MemberDirectory.Member revoke(Actor actor, String member, long version) {
        actor.own();
        verify(
                db.update(
                        """
update cw_member set version=version+1,scope_id=?,profile=jsonb_set(profile,'{enabled}','false'),
secret_hash=null,valid_until=null,modified_at=clock_timestamp()
where project=? and member=? and version=? and not retired
""",
                        UUID.randomUUID(),
                        actor.project(),
                        member,
                        version));
        audit.record(actor, "access.disabled", member + "@" + (version + 1));
        return members.get(actor.project(), member);
    }

    private static void verify(int changed) {
        if (changed != 1) throw Fault.conflict("授权版本已变更，请刷新后重试");
    }

    record Entry(String actor, String action, String target, Instant at) {}

    List<Entry> audit(Actor actor) {
        actor.own();
        return db.query(
                "select actor,action,target,created_at from cw_audit where project=? and action"
                        + " like 'access.%' order by id desc limit 100",
                (r, i) ->
                        new Entry(
                                r.getString(1),
                                r.getString(2),
                                r.getString(3),
                                r.getTimestamp(4).toInstant()),
                actor.project());
    }
}
