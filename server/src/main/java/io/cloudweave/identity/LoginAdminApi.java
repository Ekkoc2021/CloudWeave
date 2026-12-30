package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.LoginSessions.User;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/identity/admin")
class LoginAdminApi {
    private final LoginActions actions;
    private final WorkspaceDirectory spaces;
    private final LoginAccounts accounts;
    private final Federation federation;

    LoginAdminApi(
            LoginActions actions,
            WorkspaceDirectory spaces,
            LoginAccounts accounts,
            Federation federation) {
        this.actions = actions;
        this.spaces = spaces;
        this.accounts = accounts;
        this.federation = federation;
    }

    @PostMapping("/account")
    Object save(@SignedIn User u, @RequestBody LoginAccounts.Update account) {
        return actions.admin(
                u, "ACCOUNT", account.username(), () -> accounts.save(u.username(), account));
    }

    @PostMapping("/reset")
    Object reset(@SignedIn User u, @RequestBody LoginAccounts.Reset reset) {
        return actions.admin(
                u, "RESET", reset.username(), () -> accounts.reset(u.username(), reset));
    }

    @PostMapping("/tenant")
    Object save(@SignedIn User u, @RequestBody @Valid WorkspaceDirectory.Tenant tenant) {
        return actions.admin(u, "TENANT", tenant.key(), () -> spaces.save(tenant));
    }

    @PostMapping("/project")
    Object save(@SignedIn User u, @RequestBody @Valid WorkspaceDirectory.Project project) {
        return actions.admin(u, "PROJECT", project.key(), () -> spaces.save(project));
    }

    @PostMapping("/role")
    Object save(@SignedIn User u, @RequestBody @Valid WorkspaceDirectory.Role role) {
        return actions.admin(u, "ROLE", role.project() + "/" + role.key(), () -> spaces.save(role));
    }

    @PostMapping("/grant")
    Object save(@SignedIn User u, @RequestBody @Valid WorkspaceDirectory.Grant grant) {
        return actions.admin(
                u, "GRANT", grant.project() + "/" + grant.username(), () -> spaces.save(grant));
    }

    @PostMapping("/department")
    Object save(@SignedIn User u, @RequestBody @Valid WorkspaceDirectory.Department dept) {
        return actions.admin(u, "DEPARTMENT", dept.key(), () -> spaces.save(dept));
    }

    @PostMapping("/sync")
    Object sync(@SignedIn User u) {
        if (!u.superAdmin() || !u.ready()) throw Fault.forbidden();
        var entries = federation.directory();
        return actions.change(u, "SYNC", "ldap", () -> accounts.sync(entries));
    }
}
