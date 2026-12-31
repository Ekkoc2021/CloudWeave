package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Single management boundary for console workspaces. The platform controller requires a live
 * SUPER_ADMIN session on all writes. Project grants never update bootstrap/API client records.
 */
@Service
public class WorkspaceDirectory {
    public record Tenant(String key, String name, boolean enabled, @PositiveOrZero long version) {}

    public record Project(
            String key,
            String tenant,
            String name,
            boolean enabled,
            @PositiveOrZero long version) {}

    public record Department(
            String key, String name, String parent, @PositiveOrZero long version) {}

    public record Role(
            String project,
            String key,
            String name,
            String baseRole,
            @NotNull @Valid Rights rights,
            @Min(1) @Max(1000) int maxInFlight,
            @PositiveOrZero long version) {}

    public record Grant(
            String project,
            @NotBlank @Size(max = 48) String username,
            String role,
            boolean enabled,
            @PositiveOrZero long version,
            String reviewMember,
            boolean requiresProof,
            String roleName) {}

    public record Snapshot(
            List<Tenant> tenants,
            List<Project> projects,
            List<Department> departments,
            List<Role> roles,
            List<Grant> grants) {}

    private final JdbcTemplate db;
    private final Json json;
    private final WorkspaceAccess access;
    private final WorkspaceDepartments departments;
    // ToolCatalog also resolves users. Resolve the target validator only on role writes.
    private final ObjectProvider<Memberships> memberships;

    WorkspaceDirectory(JdbcTemplate db, Json json, ObjectProvider<Memberships> memberships) {
        this.db = db;
        this.json = json;
        this.access = new WorkspaceAccess(db, json);
        this.departments = new WorkspaceDepartments(db);
        this.memberships = memberships;
    }

    @Transactional
    public void initialize(Set<String> projects) {
        if (projects.isEmpty()) return;
        db.update(
                """
                insert into cw_space_tenant(tenant,name,enabled) values ('legacy','原有项目',true)
                on conflict (tenant) do nothing
                """);
        // Never reopen a suspended project or overwrite a display name on restart.
        for (String project : projects.stream().sorted().toList()) {
            db.update(
                    """
insert into cw_space_project(project,tenant,name,enabled) values (?,'legacy',?,true)
on conflict (project) do nothing
""",
                    Json.key(project),
                    project);
        }
    }

    @Transactional(readOnly = true)
    public Snapshot snapshot(String username, boolean superAdmin) {
        return access.snapshot(username, superAdmin);
    }

    public void requireEnabled(String project) {
        access.requireEnabled(project);
    }

    Actor resolveTicket(java.util.UUID id, String digest, boolean requireMfa) {
        return access.resolveTicket(id, digest, requireMfa);
    }

    public Actor actor(
            String username, boolean superAdmin, String project, String client, Instant expiry) {
        return access.actor(username, superAdmin, Json.key(project), client, expiry);
    }

    @Transactional
    public void save(Tenant t) {
        var key = Json.key(t.key());
        var name = label(t.name());
        if (t.version() == 0) {
            if (key.equals("legacy")) throw Fault.invalid("legacy 为原有项目保留，请使用其他标识");
            change(
                    """
                    insert into cw_space_tenant(tenant,name,enabled) values (?,?,?)
                    """,
                    key,
                    name,
                    t.enabled());
            return;
        }
        change(
                """
                update cw_space_tenant set name=?,enabled=?,version=version+1
                where tenant=? and version=?
                """,
                name,
                t.enabled(),
                key,
                t.version());
        var projects =
                db.queryForList(
                        "select project from cw_space_project where tenant=? order by project",
                        String.class,
                        key);
        for (var project : projects) LoginSessions.invalidateProject(db, project);
    }

    @Transactional
    public void save(Project p) {
        var project = Json.key(p.key());
        var tenant = Json.key(p.tenant());
        var name = label(p.name());
        if (p.version() == 0) {
            change(
                    """
                    insert into cw_space_project(project,tenant,name,enabled) values (?,?,?,?)
                    """,
                    project,
                    tenant,
                    name,
                    p.enabled());
            return;
        }
        // Changing tenant would silently move all existing agents, tool grants and audit history.
        change(
                """
                update cw_space_project set name=?,enabled=?,version=version+1
                where project=? and tenant=? and version=?
                """,
                name,
                p.enabled(),
                project,
                tenant,
                p.version());
        LoginSessions.invalidateProject(db, project);
    }

    @Transactional
    public void save(Department department) {
        departments.save(department);
    }

    public boolean hasDepartment(String key) {
        return departments.has(key);
    }

    @Transactional
    public String importDepartment(String path) {
        return departments.importPath(path);
    }

    @Transactional
    public void save(Role r) {
        var project = Json.key(r.project());
        var key = Json.key(r.key());
        var name = label(r.name());
        checkRole(r);
        lockProject(project);
        // Same target validation as API keys, with a non-resolvable projection for this project.
        var owner = new Actor(project, "validation", "validation", true, Set.of(), Set.of());
        memberships.getObject().validateTargets(owner, r.rights());
        if (r.version() == 0) {
            change(
                    """
                    insert into cw_space_role(project,role_key,name,base_role,rights,max_in_flight)
                    values (?,?,?,?,?::jsonb,?)
                    """,
                    project,
                    key,
                    name,
                    r.baseRole(),
                    json.write(r.rights()),
                    r.maxInFlight());
            return;
        }
        change(
                """
                update cw_space_role set name=?,base_role=?,rights=?::jsonb,max_in_flight=?,
                version=version+1 where project=? and role_key=? and version=?
                """,
                name,
                r.baseRole(),
                json.write(r.rights()),
                r.maxInFlight(),
                project,
                key,
                r.version());
        validateLinks(project, key, null);
        LoginSessions.invalidateRole(db, project, key);
    }

    static void checkRole(Role r) {
        if (r.baseRole() == null
                || !Set.of("ADMIN", "DEVELOPER", "VIEWER", "REVIEWER").contains(r.baseRole()))
            throw Fault.invalid("自定义角色只能基于项目管理员、开发者、使用者或工具审批人");
        if (r.maxInFlight() < 1 || r.maxInFlight() > 1000) throw Fault.invalid("成员并发上限应为 1 至 1000");
        if (r.rights() == null
                || r.rights().agents() == null
                || r.rights().documents() == null
                || r.rights().objects() == null) throw Fault.invalid("请明确填写应用、文档和工具对象授权，未授权项使用空列表");
        r.rights().check();
        if ("REVIEWER".equals(r.baseRole())
                && (r.rights().agents().isEmpty()
                        || r.rights().objects().isEmpty()
                        || !r.rights().documents().isEmpty()
                        || r.rights().objects().stream()
                                .anyMatch(v -> v.indexOf('/') < 0 || v.contains(":"))))
            throw Fault.invalid("工具审批人须指定应用与可审工具对象，不可授权文档或联合对象");
    }

    @Transactional
    public void save(Grant g) {
        var project = Json.key(g.project());
        if (g.username() == null || g.username().isBlank() || g.username().length() > 48)
            throw Fault.invalid("请选择平台账号");
        if (g.role() == null || !Set.of("OWNER", "ADMIN", "DEVELOPER", "VIEWER").contains(g.role()))
            Json.key(g.role());
        if (g.enabled()
                && db.queryForList(
                                "select username from cw_account where username=? and not"
                                    + " offboarded for share",
                                String.class,
                                g.username())
                        .isEmpty()) throw Fault.conflict("账号不存在或已离职");
        lockProject(project);
        // Only proof of both credentials can create a link, never a submitted grant field.
        if (g.reviewMember() != null
                && !Boolean.TRUE.equals(
                        db.queryForObject(
                                "select exists(select 1 from cw_space_grant where project=? and"
                                        + " username=? and review_member=?)",
                                Boolean.class,
                                project,
                                g.username(),
                                g.reviewMember()))) throw Fault.forbidden();
        if (g.version() == 0) {
            change(
                    """
                    insert into cw_space_grant(project,username,role_key,enabled) values (?,?,?,?)
                    """,
                    project,
                    g.username(),
                    g.role(),
                    g.enabled());
        } else {
            change(
                    """
                    update cw_space_grant set role_key=?,enabled=?,version=version+1
                    where project=? and username=? and version=?
                    """,
                    g.role(),
                    g.enabled(),
                    project,
                    g.username(),
                    g.version());
        }
        if (g.enabled()) validateLinks(project, null, g.username());
        LoginSessions.invalidateMember(db, project, g.username());
    }

    // Validate only affected grants. Never prevent a suspension if old permissions were narrowed.
    private void validateLinks(String project, String role, String username) {
        String sql =
                """
                select exists (
                    select 1 from cw_space_grant g
                    join cw_member m on m.project=g.project and m.member=g.review_member
                    left join cw_space_role r on r.project=g.project and r.role_key=g.custom_key
                    where g.project=? and g.enabled and g.review_member is not null
                    and (r.base_role is distinct from 'REVIEWER'
                         or (m.profile->'rights'->'objects' @> (r.rights->'objects')) is not true)
                    and (g.custom_key=? or g.username=?))
                """;
        if (Boolean.TRUE.equals(db.queryForObject(sql, Boolean.class, project, role, username)))
            throw Fault.conflict("已绑定审批身份仅可使用原工具对象范围内的工具审批角色");
    }

    /** Serialize role/grant changes with ticket issuance in this project only. */
    void lockProject(String project) {
        if (db.queryForList(
                        "select project from cw_space_project where project=? for update",
                        String.class,
                        project)
                .isEmpty()) throw Fault.missing();
    }

    private void change(String sql, Object... args) {
        try {
            changed(db.update(sql, args));
        } catch (DataIntegrityViolationException ex) {
            throw Fault.conflict("标识已占用，或引用的租户、账号、项目角色不存在。请刷新后核对");
        }
    }

    static void changed(int count) {
        if (count != 1) throw Fault.conflict("配置已变更或不在当前租户，请刷新后重试");
    }

    static String label(String value) {
        if (value == null
                || value.isBlank()
                || value.strip().length() > 100
                || value.chars().anyMatch(Character::isISOControl))
            throw Fault.invalid("请输入 1 至 100 字的有效名称");
        return value.strip();
    }
}
