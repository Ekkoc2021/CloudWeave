package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.MemberProfile.Channel;
import io.cloudweave.identity.WorkspaceDirectory.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.*;

/** Read side of the console workspace. Every grant is resolved in the requested project. */
final class WorkspaceAccess {
    private static final Rights EMPTY = new Rights(Set.of(), Set.of(), Set.of());

    private final JdbcTemplate db;
    private final Json json;

    WorkspaceAccess(JdbcTemplate db, Json json) {
        this.db = db;
        this.json = json;
    }

    Snapshot snapshot(String username, boolean superAdmin) {
        if (superAdmin) {
            return new Snapshot(
                    db.query(
                            "select * from cw_space_tenant order by tenant",
                            (r, n) ->
                                    new Tenant(
                                            r.getString("tenant"),
                                            r.getString("name"),
                                            r.getBoolean("enabled"),
                                            r.getLong("version"))),
                    db.query(
                            "select * from cw_space_project order by tenant,project",
                            (r, n) ->
                                    new Project(
                                            r.getString("project"),
                                            r.getString("tenant"),
                                            r.getString("name"),
                                            r.getBoolean("enabled"),
                                            r.getLong("version"))),
                    db.query(
                            "select * from cw_department order by name,department",
                            (r, n) ->
                                    new Department(
                                            r.getString("department"),
                                            r.getString("name"),
                                            r.getString("parent"),
                                            r.getLong("version"))),
                    db.query(
                            "select * from cw_space_role order by project,role_key",
                            (r, n) ->
                                    new Role(
                                            r.getString("project"),
                                            r.getString("role_key"),
                                            r.getString("name"),
                                            r.getString("base_role"),
                                            json.read(r.getString("rights"), Rights.class),
                                            r.getInt("max_in_flight"),
                                            r.getLong("version"))),
                    db.query(
                            "select * from cw_space_grant order by project,username",
                            (r, n) ->
                                    new Grant(
                                            r.getString("project"),
                                            r.getString("username"),
                                            r.getString("role_key"),
                                            r.getBoolean("enabled"),
                                            r.getLong("version"),
                                            r.getString("review_member"),
                                            false,
                                            null)));
        }

        var tenants = new LinkedHashMap<String, Tenant>();
        var projects = new ArrayList<Project>();
        var grants = new ArrayList<Grant>();
        db.query(
                """
select p.project,p.tenant,p.name,p.version,t.name tenant_name,t.version tenant_version,
       g.role_key,g.version grant_version,g.review_member,r.name role_name,
       (r.base_role='REVIEWER' and g.review_member is null and exists (
          select 1 from cw_member m where m.project=g.project and m.member=g.username
       )) requires_proof
from cw_space_grant g
join cw_space_project p using(project)
join cw_space_tenant t using(tenant)
join cw_account a using(username)
left join cw_space_role r on r.project=g.project and r.role_key=g.custom_key
where g.username=? and a.enabled and g.enabled and p.enabled and t.enabled
order by p.tenant,p.project
""",
                r -> {
                    var tenant = r.getString("tenant");
                    var project = r.getString("project");
                    tenants.putIfAbsent(
                            tenant,
                            new Tenant(
                                    tenant,
                                    r.getString("tenant_name"),
                                    true,
                                    r.getLong("tenant_version")));
                    projects.add(
                            new Project(
                                    project,
                                    tenant,
                                    r.getString("name"),
                                    true,
                                    r.getLong("version")));
                    grants.add(
                            new Grant(
                                    project,
                                    username,
                                    r.getString("role_key"),
                                    true,
                                    r.getLong("grant_version"),
                                    r.getString("review_member"),
                                    r.getBoolean("requires_proof"),
                                    r.getString("role_name")));
                },
                username);
        return new Snapshot(List.copyOf(tenants.values()), projects, List.of(), List.of(), grants);
    }

    /** Existing integrations may have no directory row yet. Explicit suspension always prevails. */
    void requireEnabled(String project) {
        if (Boolean.TRUE.equals(
                db.queryForObject(
                        """
                        select exists (
                            select 1 from cw_space_project p join cw_space_tenant t using(tenant)
                            where p.project=? and (not p.enabled or not t.enabled)
                        )
                        """,
                        Boolean.class,
                        project))) throw Fault.forbidden();
    }

    Actor actor(
            String username, boolean superAdmin, String project, String client, Instant expiry) {
        if (expiry == null || !expiry.isAfter(Instant.now())) throw Fault.forbidden();

        // A write transaction issues a new ticket. Serialize only that path with grant changes.
        // Use a fresh READ COMMITTED snapshot after waiting for any in-progress change.
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            db.queryForList(
                    """
                    select p.project from cw_space_project p join cw_space_tenant t using(tenant)
                    where p.project=? for share of t,p
                    """,
                    String.class,
                    project);
        }

        return db
                .query(
                        "select "
                                + FIELDS
                                + " from cw_account a join cw_space_project p on p.project=? "
                                + GRANT
                                + " and a.username=? and a.super_admin=?",
                        (r, n) -> mapGrant(r, project, client, username, expiry),
                        project,
                        username,
                        superAdmin)
                .stream()
                .findFirst()
                .orElseThrow(Fault::forbidden);
    }

    private static final String FIELDS =
            "a.super_admin, g.role_key, g.review_member, r.base_role, r.rights, r.max_in_flight";
    private static final String GRANT =
            """
join cw_space_tenant t on t.tenant=p.tenant
left join cw_space_grant g on g.project=p.project and g.username=a.username and g.enabled
left join cw_space_role r on r.project=p.project and r.role_key=g.custom_key
where a.enabled and not a.must_change and t.enabled and p.enabled
  and (a.super_admin or g.role_key is not null)
  and (a.super_admin or r.base_role is distinct from 'REVIEWER' or g.review_member is not null
       or not exists (select 1 from cw_member m where m.project=p.project and m.member=a.username))
  and (a.super_admin or g.review_member is null or (r.base_role='REVIEWER' and exists (
      select 1 from cw_member linked where linked.project=p.project and linked.member=g.review_member
        and linked.profile->>'role'='ADMIN' and linked.profile->>'channel'='KEY'
        and linked.profile->>'enabled'='true'
        and linked.profile->'rights'->'objects' @> (r.rights->'objects'))))
  and not exists (select 1 from cw_member m where m.project=p.project
                 and m.member='u.' || a.username)
""";

    // Project only active approval subjects. These are never issued a login session or a ticket.
    List<LocalDutyDirectory.Candidate> duty(String project, String username, boolean requireMfa) {
        String query =
                "select a.username,a.display_name,"
                        + FIELDS
                        + " from cw_account a join cw_space_project p on p.project=? "
                        + GRANT
                        + """
  and (a.super_admin or coalesce(r.base_role,g.role_key) in ('OWNER','ADMIN','REVIEWER'))
"""
                        + (requireMfa ? " and a.mfa_secret is not null " : "")
                        + (username == null ? " order by a.username" : " and a.username=?");
        return db.query(
                query,
                (r, n) -> {
                    var name = r.getString("username");
                    var projected = mapGrant(r, project, "duty-projection", name, Instant.EPOCH);
                    return new LocalDutyDirectory.Candidate(
                            name, r.getString("display_name"), projected.role().name(), projected);
                },
                username == null ? new Object[] {project} : new Object[] {project, username});
    }

    // Single statement, single MVCC snapshot. No cached grant survives a revocation.
    Actor resolveTicket(UUID id, String digest, boolean requireMfa) {
        String sql =
                "select "
                        + FIELDS
                        + """
, k.id, k.project, s.username, s.expires_at
from cw_console_ticket k join cw_login_session s on s.id=k.session_id
join cw_account a on a.username=s.username join cw_space_project p on p.project=k.project
"""
                        + GRANT
                        + """
                         and s.expires_at>clock_timestamp() and (not ? or a.mfa_secret is not null)
                        """
                        + (id == null ? " and k.token_hash=?" : " and k.id=?");
        return db
                .query(
                        sql,
                        (r, n) ->
                                mapGrant(
                                        r,
                                        r.getString("project"),
                                        "w." + r.getObject("id"),
                                        r.getString("username"),
                                        r.getTimestamp("expires_at").toInstant()),
                        requireMfa,
                        id == null ? digest : id)
                .stream()
                .findFirst()
                .orElseThrow(Fault::forbidden);
    }

    private Actor mapGrant(
            java.sql.ResultSet r, String project, String client, String username, Instant expiry)
            throws java.sql.SQLException {
        if (r.getBoolean("super_admin"))
            return projectActor(
                    project, client, username, expiry, MemberProfile.Role.OWNER, EMPTY, 1000);
        var base = r.getString("base_role");
        if ("REVIEWER".equals(base)) {
            var member = r.getString("review_member");
            return new Actor(
                    project,
                    client,
                    member == null ? "u." + username : member,
                    false,
                    Set.of(),
                    Set.of(),
                    MemberProfile.Role.REVIEWER,
                    Channel.CONSOLE,
                    false,
                    r.getInt("max_in_flight"),
                    expiry,
                    json.read(r.getString("rights"), Rights.class));
        }
        if (base == null)
            return projectActor(
                    project,
                    client,
                    username,
                    expiry,
                    MemberProfile.Role.valueOf(r.getString("role_key")),
                    EMPTY,
                    2);
        return projectActor(
                project,
                client,
                username,
                expiry,
                MemberProfile.Role.valueOf(base),
                json.read(r.getString("rights"), Rights.class),
                r.getInt("max_in_flight"));
    }

    static Actor projectActor(
            String project,
            String client,
            String username,
            Instant expiry,
            MemberProfile.Role role,
            Rights rights,
            int maxInFlight) {
        return new Actor(
                project,
                client,
                "u." + username,
                role == MemberProfile.Role.OWNER || role == MemberProfile.Role.ADMIN,
                rights.agents(),
                rights.libraries(),
                role,
                Channel.CONSOLE,
                false,
                maxInFlight,
                expiry,
                rights);
    }
}
