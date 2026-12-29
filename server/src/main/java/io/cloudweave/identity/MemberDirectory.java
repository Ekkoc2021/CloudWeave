package io.cloudweave.identity;

import io.cloudweave.common.*;
import io.cloudweave.identity.MemberProfile.*;

import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Repository;

import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * Every lookup is against the current grant. A previous scope cannot regain access after
 * re-enabling a member.
 */
@Repository
class MemberDirectory {
    record Member(
            String project,
            String member,
            long version,
            UUID scopeId,
            MemberProfile profile,
            Instant validUntil) {}

    private final JdbcTemplate db;
    private final Json json;

    MemberDirectory(JdbcTemplate db, Json json) {
        this.db = db;
        this.json = json;
    }

    private Member map(ResultSet r, int i) throws SQLException {
        var until = r.getTimestamp("valid_until");
        return new Member(
                r.getString("project"),
                r.getString("member"),
                r.getLong("version"),
                r.getObject("scope_id", UUID.class),
                json.read(r.getString("profile"), MemberProfile.class),
                until == null ? null : until.toInstant());
    }

    List<Member> list(String project) {
        return db.query(
                "select * from cw_member where project=? order by member", this::map, project);
    }

    Member get(String project, String member) {
        return db
                .query(
                        "select * from cw_member where project=? and member=?",
                        this::map,
                        project,
                        member)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    Optional<Actor> enterprise(EnterpriseTokens.Binding b) {
        return db
                .query(
                        """
                        select * from cw_member where project=? and profile->>'channel'='ENTERPRISE'
                        and profile->>'clientId'=? and profile->>'subject'=?
                        """,
                        this::map,
                        b.project(),
                        b.clientId(),
                        b.subject())
                .stream()
                .findFirst()
                .flatMap(m -> active(m, b.expiry()));
    }

    // Recheck database expiry on every key path as well as application time in active().
    // Clock skew must not extend a key's lifetime for background workers.
    Optional<Actor> token(String token) {
        String hash = Credential.digest(token);
        if (token.startsWith("cw8_d_")) return delegated("d.secret_hash=?", hash);
        return db
                .query(
                        "select * from cw_member where secret_hash=? and profile->>'channel'='KEY'"
                            + " and valid_until>clock_timestamp()",
                        this::map,
                        hash)
                .stream()
                .findFirst()
                .flatMap(m -> active(m, null));
    }

    Optional<Actor> current(String project, String client, String user, Instant expiry) {
        if (client.startsWith("d."))
            return delegated(
                    "d.id=? and d.project=? and d.member=?",
                    UUID.fromString(client.substring(2)),
                    project,
                    user);
        return db
                .query(
                        "select * from cw_member where project=? and member=? and scope_id=? and"
                            + " (profile->>'channel'<>'KEY' or valid_until>clock_timestamp())",
                        this::map,
                        project,
                        user,
                        UUID.fromString(client.substring(2)))
                .stream()
                .findFirst()
                .flatMap(m -> active(m, expiry));
    }

    private Optional<Actor> active(Member m, Instant enterpriseExpiry) {
        var p = m.profile();
        var expiry = p.channel() == Channel.KEY ? m.validUntil() : enterpriseExpiry;
        if (!p.enabled() || expiry == null || !expiry.isAfter(Instant.now()))
            return Optional.empty();
        var r = p.rights();
        return Optional.of(
                new Actor(
                        m.project(),
                        "m." + m.scopeId(),
                        m.member(),
                        p.role() == Role.ADMIN,
                        r.agents(),
                        r.libraries(),
                        p.role(),
                        p.channel(),
                        p.delegable(),
                        p.maxInFlight(),
                        expiry,
                        r));
    }

    private Optional<Actor> delegated(String where, Object... params) {
        return db
                .query(
                        """
select m.*, d.id, d.rights, d.expires_at from cw_delegation d
join cw_member m on m.project=d.project and m.member=d.member and m.scope_id=d.parent_scope
where d.revoked_at is null and d.expires_at>clock_timestamp()
and (m.profile->>'channel'<>'KEY' or m.valid_until>clock_timestamp()) and
"""
                                + where,
                        (rs, i) -> {
                            var m = map(rs, i);
                            var r = json.read(rs.getString("rights"), Rights.class);
                            var id = rs.getString("id");
                            var expires = rs.getTimestamp("expires_at").toInstant();
                            return active(m, expires)
                                    .filter(a -> a.delegable() && a.rights().covers(r))
                                    .map(a -> a.maxInFlight())
                                    .map(
                                            limit ->
                                                    new Actor(
                                                            m.project(),
                                                            "d." + id,
                                                            m.member(),
                                                            false,
                                                            r.agents(),
                                                            r.libraries(),
                                                            Role.VIEWER,
                                                            Channel.DELEGATED,
                                                            false,
                                                            limit,
                                                            expires,
                                                            r));
                        },
                        params)
                .stream()
                .findFirst()
                .flatMap(a -> a);
    }
}
