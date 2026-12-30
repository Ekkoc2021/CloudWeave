package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.LoginSessions.User;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.function.Supplier;

@RestController
@RequestMapping("/identity")
class LoginApi {
    record Setup(String setupToken, String username, String displayName, String password) {}

    record Login(String username, String password, String otp) {}

    record Oidc(String binding, String code, String state, String otp) {}

    record Password(String currentPassword, String password) {}

    record Mfa(String password, String otp) {}

    record Enter(String project) {}

    record Revoke(UUID id) {}

    private final LoginAccounts accounts;
    private final LoginPolicy policy;
    private final LoginSessions sessions;
    private final LoginManager manager;
    private final Federation federation;
    private final WorkspaceDirectory spaces;
    private final LoginActions actions;
    private final LoginEvents events;

    LoginApi(
            LoginAccounts accounts,
            LoginPolicy policy,
            LoginSessions sessions,
            LoginManager manager,
            Federation federation,
            WorkspaceDirectory spaces,
            LoginActions actions,
            LoginEvents events) {
        this.accounts = accounts;
        this.policy = policy;
        this.sessions = sessions;
        this.manager = manager;
        this.federation = federation;
        this.spaces = spaces;
        this.actions = actions;
        this.events = events;
    }

    @GetMapping("/status")
    Object status() {
        boolean ready = accounts.installed();
        return Map.of(
                "initialized",
                ready,
                "setupEnabled",
                !ready && policy.configured(),
                "oidcEnabled",
                ready && federation.oidcEnabled(),
                "ldapEnabled",
                ready && federation.ldapEnabled(),
                "mfaAvailable",
                policy.otp != null,
                "mfaRequired",
                policy.required);
    }

    @PostMapping("/setup")
    Object setup(@RequestBody Setup s, HttpServletRequest request) {
        return actions.signIn(
                request.getRemoteAddr(),
                "setup",
                s.username(),
                "SETUP",
                () ->
                        actions.transaction(
                                () -> {
                                    accounts.setup(
                                            s.setupToken(),
                                            s.username(),
                                            s.displayName(),
                                            s.password());
                                    events.add(s.username(), "SETUP", "platform", true);
                                    return LoginActions.OK;
                                }));
    }

    @PostMapping("/login")
    Object login(@RequestBody Login body, HttpServletRequest request) {
        return actions.signIn(
                request.getRemoteAddr(),
                "local:" + body.username(),
                body.username(),
                "LOGIN",
                () ->
                        actions.transaction(
                                () -> manager.local(body.username(), body.password(), body.otp())));
    }

    @PostMapping("/ldap")
    Object ldap(@RequestBody Login body, HttpServletRequest request) {
        return actions.signIn(
                request.getRemoteAddr(),
                "ldap:" + body.username(),
                body.username(),
                "LDAP",
                () -> {
                    var subject = federation.ldap(body.username(), body.password());
                    return mapped(subject, body.otp());
                });
    }

    private Object mapped(Federation.Subject subject, String otp) {
        return actions.transaction(
                () -> {
                    Object result = manager.federated(subject, otp);
                    if (result instanceof LoginManager.Unbound)
                        events.add("anonymous", "UNBOUND", subject.provider(), false);
                    return result;
                });
    }

    @PostMapping("/oidc/start")
    Object start(@RequestBody Oidc o, HttpServletRequest request) {
        return actions.signIn(
                request.getRemoteAddr(),
                "oidc:" + request.getRemoteAddr(),
                "anonymous",
                "OIDC_START",
                () -> Map.of("url", federation.begin(o.binding())));
    }

    @PostMapping("/oidc/callback")
    Object callback(@RequestBody Oidc o, HttpServletRequest request) {
        return actions.signIn(
                request.getRemoteAddr(),
                "callback:" + request.getRemoteAddr(),
                "anonymous",
                "OIDC",
                () -> mapped(federation.callback(o.code(), o.state(), o.binding()), o.otp()));
    }

    @GetMapping("/overview")
    Object overview(@SignedIn User u) {
        var me = accounts.get(u.username());
        return Map.of(
                "me",
                me,
                "accounts",
                u.superAdmin() ? accounts.list() : List.of(me),
                "workspace",
                spaces.snapshot(u.username(), u.superAdmin()),
                "sessions",
                sessions.list(u),
                "events",
                events.recent(u));
    }

    @PostMapping("/enter")
    Object enter(@SignedIn User u, @RequestBody Enter enter) {
        return actions.change(
                u, "ENTER", enter.project(), () -> sessions.enter(u, enter.project()));
    }

    @PostMapping("/logout")
    Object logout(@SignedIn User u) {
        return revoke(u, new Revoke(u.id()));
    }

    @PostMapping("/revoke")
    Object revoke(@SignedIn User u, @RequestBody Revoke body) {
        if (body.id() == null) throw Fault.invalid("请选择会话");
        return actions.change(
                u,
                u.id().equals(body.id()) ? "LOGOUT" : "REVOKE",
                body.id().toString(),
                () -> {
                    sessions.revoke(u, body.id());
                    return LoginActions.OK;
                });
    }

    private Object security(
            User u, HttpServletRequest request, String action, Supplier<Object> work) {
        String bucket = "safety:" + u.username();
        events.reserve(request.getRemoteAddr(), bucket);
        Object result = actions.change(u, action, u.username(), work);
        events.clear(bucket);
        return result;
    }

    @PostMapping("/password")
    Object password(@SignedIn User u, @RequestBody Password p, HttpServletRequest request) {
        return security(
                u,
                request,
                "PASSWORD",
                () -> {
                    manager.change(u, p.currentPassword(), p.password());
                    return LoginActions.OK;
                });
    }

    @PostMapping("/mfa/start")
    Object enroll(@SignedIn User u, @RequestBody Mfa m, HttpServletRequest request) {
        return security(u, request, "MFA_START", () -> manager.start(u, m.password()));
    }

    @PostMapping("/mfa/confirm")
    Object confirm(@SignedIn User u, @RequestBody Mfa m, HttpServletRequest request) {
        return security(
                u,
                request,
                "MFA_CONFIRM",
                () -> {
                    manager.confirm(u, m.otp());
                    return LoginActions.OK;
                });
    }

    @PostMapping("/mfa/disable")
    Object disable(@SignedIn User u, @RequestBody Mfa m, HttpServletRequest request) {
        return security(
                u,
                request,
                "MFA_DISABLE",
                () -> {
                    manager.disable(u, m.password(), m.otp());
                    return LoginActions.OK;
                });
    }
}

@RestController
class ConsoleExit {
    private final LoginSessions sessions;

    ConsoleExit(LoginSessions sessions) {
        this.sessions = sessions;
    }

    @PostMapping("/v1/console/logout")
    Object leave(@Caller Actor actor) {
        sessions.leave(actor);
        return LoginActions.OK;
    }
}
