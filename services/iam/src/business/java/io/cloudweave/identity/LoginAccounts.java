package io.cloudweave.identity;

import static io.cloudweave.identity.LoginPolicy.*;

import io.cloudweave.common.Fault;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
class LoginAccounts {
    record Account(
            String username,
            String displayName,
            boolean enabled,
            boolean superAdmin,
            long version,
            String department,
            boolean mfaEnabled,
            boolean mustChangePassword,
            String oidcSubject,
            String ldapSubject,
            boolean offboarded,
            boolean scim) {}

    record Update(
            String username,
            String displayName,
            String department,
            Boolean superAdmin,
            Boolean enabled,
            long version,
            String password,
            String oidcSubject,
            String ldapSubject) {}

    record Reset(String username, long version, String password, boolean clearMfa) {}

    record Sync(int created, int updated, int skipped) {}

    private static final RowMapper<Account> MAP =
            (r, n) ->
                    new Account(
                            r.getString("username"),
                            r.getString("display_name"),
                            r.getBoolean("enabled"),
                            r.getBoolean("super_admin"),
                            r.getLong("version"),
                            r.getString("department"),
                            r.getString("mfa_secret") != null,
                            r.getBoolean("must_change"),
                            r.getString("oidc_subject"),
                            r.getString("ldap_subject"),
                            r.getBoolean("offboarded"),
                            r.getObject("scim_id") != null);

    private final JdbcTemplate db;
    private final LoginPolicy policy;
    private final WorkspaceDirectory spaces;

    LoginAccounts(JdbcTemplate db, LoginPolicy policy, WorkspaceDirectory spaces) {
        this.db = db;
        this.policy = policy;
        this.spaces = spaces;
    }

    boolean installed() {
        return Boolean.TRUE.equals(
                db.queryForObject("select exists(select 1 from cw_install)", Boolean.class));
    }

    void setup(String token, String name, String display, String password) {
        if (installed()) throw Fault.conflict("已完成初始化，请登录");
        policy.verifySetup(token);
        db.update(
                """
                insert into cw_account(username,display_name,password_hash,super_admin)
                values(?,?,?,true)
                """,
                username(name),
                label(display),
                policy.encode(password, name));
        // This single-row insert wins the initialization race. A duplicate rolls back both writes.
        db.update("insert into cw_install(singleton,created_by) values(true,?)", name);
    }

    Account get(String name) {
        return db.query("select * from cw_account where username=?", MAP, name).stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    List<Account> list() {
        return db.query("select * from cw_account order by username", MAP);
    }

    private String binding(String value) {
        if (value == null || value.isBlank()) return null;
        if (value.length() > 512 || value.chars().anyMatch(c -> c < 33 || c > 126))
            throw Fault.invalid("请粘贴登录结果中的完整外部标识");
        return value;
    }

    private String target(String actor, String value) {
        if (username(value).equals(actor)) throw Fault.invalid("请通过个人安全设置管理自己");
        return value;
    }

    void save(String actor, Update a) {
        String name = target(actor, a.username());
        String display = label(a.displayName());
        if (a.enabled() == null || a.superAdmin() == null) throw Fault.invalid("请确认角色与启用状态");
        String oidc = binding(a.oidcSubject()), ldap = binding(a.ldapSubject());
        boolean external = oidc != null || ldap != null;
        if (external
                && (a.superAdmin() || (oidc != null && ldap != null) || hasPassword(a.password())))
            throw Fault.invalid("外部身份只支持一种登录方式，不能同时设置本地密码或平台超级管理员");
        String dept = a.department() == null || a.department().isBlank() ? null : a.department();
        if (dept != null && !spaces.hasDepartment(dept)) throw Fault.invalid("请选择已有部门");
        if (a.version() == 0) {
            db.update(
                    """
insert into cw_account(username,display_name,department,super_admin,enabled,password_hash,
                       must_change,oidc_subject,ldap_subject)
values(?,?,?,?,?,?,?,?,?)
""",
                    name,
                    display,
                    dept,
                    a.superAdmin(),
                    a.enabled(),
                    external ? null : policy.encode(a.password(), name),
                    !external,
                    oidc,
                    ldap);
        } else {
            Account old = get(name);
            if (old.offboarded()) throw Fault.conflict("已离职账号不能恢复，请为新员工创建新账号");
            if (old.scim()
                    && (!Objects.equals(old.displayName(), display)
                            || !Objects.equals(old.department(), dept)))
                throw Fault.conflict("目录托管账号仅允许变更启用状态");
            if (old.enabled() && old.superAdmin() && (!a.enabled() || !a.superAdmin()))
                requireAnotherAdmin(name);
            if (hasPassword(a.password())
                    || !Objects.equals(old.oidcSubject(), oidc)
                    || !Objects.equals(old.ldapSubject(), ldap))
                throw Fault.invalid("不可换绑外部身份或直接更改密码，请另建账号或使用重置密码");
            changed(
                    db.update(
                            """
update cw_account set display_name=?,department=?,super_admin=?,enabled=?,
   oidc_subject=?,ldap_subject=?,version=version+1
where username=? and version=? and not offboarded
""",
                            display,
                            dept,
                            a.superAdmin(),
                            a.enabled(),
                            oidc,
                            ldap,
                            name,
                            a.version()));
            revoke(name);
        }
    }

    void requireAnotherAdmin(String name) {
        if (!Boolean.TRUE.equals(
                db.queryForObject(
                        "select exists(select 1 from cw_account where username<>? and enabled and"
                            + " super_admin)",
                        Boolean.class,
                        name))) throw Fault.conflict("至少保留一个启用的超级管理员");
    }

    private boolean hasPassword(String password) {
        return password != null && !password.isEmpty();
    }

    private void changed(int count) {
        if (count != 1) throw Fault.conflict("账号已变更，请刷新后重试");
    }

    void revoke(String name) {
        db.update("delete from cw_login_session where username=?", name);
    }

    void reset(String actor, Reset r) {
        String name = target(actor, r.username());
        Account a = get(name);
        boolean external = a.ldapSubject() != null || a.oidcSubject() != null;
        if (external && (!r.clearMfa() || hasPassword(r.password())))
            throw Fault.invalid("外部账号只能清除本地动态验证器，请到身份提供方重置密码");
        changed(
                db.update(
                        """
                        update cw_account set password_hash=?,must_change=?,
                          mfa_secret=case when ? then null else mfa_secret end,
                          mfa_step=case when ? then null else mfa_step end,version=version+1
                        where username=? and version=? and not offboarded
                        """,
                        external ? null : policy.encode(r.password(), name),
                        !external,
                        r.clearMfa(),
                        r.clearMfa(),
                        name,
                        r.version()));
        revoke(name);
    }

    Sync sync(List<Federation.Entry> entries) {
        int created = 0, updated = 0, skipped = 0;
        for (var entry : entries) {
            String subject = binding(entry.subject());
            if (subject == null) throw Fault.invalid("目录身份缺少稳定标识");
            String name = entry.username().toLowerCase(Locale.ROOT);
            var found =
                    db.query(
                            "select * from cw_account where ldap_subject=? for update",
                            MAP,
                            subject);
            if (found.isEmpty() && !name.matches("[a-z][a-z0-9._-]{2,47}")) {
                skipped++;
                continue;
            }
            String display = label(entry.displayName());
            String dept = spaces.importDepartment(entry.department());
            if (found.isEmpty()) {
                int inserted =
                        db.update(
                                """
insert into cw_account(username,display_name,department,ldap_subject)
values(?,?,?,?) on conflict do nothing
""",
                                name,
                                display,
                                dept,
                                subject);
                created += inserted;
                skipped += 1 - inserted;
            } else {
                updated +=
                        db.update(
                                """
update cw_account set department=?,display_name=?,version=version+1
where ldap_subject=? and not offboarded and (department is distinct from ? or display_name<>?)
""",
                                dept,
                                display,
                                subject,
                                dept,
                                display);
            }
        }
        return new Sync(created, updated, skipped);
    }
}
