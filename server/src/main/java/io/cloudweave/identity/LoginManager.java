package io.cloudweave.identity;

import static io.cloudweave.identity.LoginPolicy.*;

import io.cloudweave.common.Fault;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

@Service
class LoginManager {
    record Unbound(String unboundSubject) {}

    record Enrollment(String secret, String uri) {
        @Override
        public String toString() {
            return "Enrollment[redacted]";
        }
    }

    private record Auth(
            String name,
            boolean enabled,
            String password,
            boolean admin,
            boolean change,
            String mfa,
            Long step) {
        @Override
        public String toString() {
            return "Auth[redacted]";
        }
    }

    private final JdbcTemplate db;
    private final LoginPolicy policy;
    private final LoginAccounts accounts;
    private final LoginSessions sessions;
    private final LoginEvents events;

    LoginManager(
            JdbcTemplate db,
            LoginPolicy policy,
            LoginAccounts accounts,
            LoginSessions sessions,
            LoginEvents events) {
        this.db = db;
        this.policy = policy;
        this.accounts = accounts;
        this.sessions = sessions;
        this.events = events;
    }

    private Auth read(String where, String value) {
        return db
                .query(
                        "select * from cw_account where " + where + "=? for update",
                        (r, n) ->
                                new Auth(
                                        r.getString("username"),
                                        r.getBoolean("enabled"),
                                        r.getString("password_hash"),
                                        r.getBoolean("super_admin"),
                                        r.getBoolean("must_change"),
                                        r.getString("mfa_secret"),
                                        r.getObject("mfa_step", Long.class)),
                        value)
                .stream()
                .findFirst()
                .orElse(null);
    }

    LoginSessions.Login local(String name, String password, String otp) {
        Auth a = read("username", username(name));
        if (!policy.matches(password, a == null ? null : a.password())) throw denied();
        return issue(a, otp, "LOGIN");
    }

    Object federated(Federation.Subject subject, String otp) {
        String field =
                switch (subject.provider()) {
                    case "LDAP" -> "ldap_subject";
                    case "OIDC" -> "oidc_subject";
                    default -> throw denied();
                };
        Auth a = read(field, subject.subject());
        if (a == null) return new Unbound(subject.subject());
        return issue(a, otp, subject.provider());
    }

    private LoginSessions.Login issue(Auth a, String otp, String method) {
        if (!a.enabled()) throw denied();
        if (a.mfa() != null) {
            long step = verify(a, otp);
            db.update("update cw_account set mfa_step=? where username=?", step, a.name());
        }
        var login = sessions.issue(a.name(), a.admin(), a.change(), a.mfa() != null);
        events.add(a.name(), method, "session", true);
        return login;
    }

    private LoginOtp provider() {
        if (policy.otp == null) throw new Fault(503, "MFA_DISABLED", "请先配置用于保护动态验证器的部署密钥");
        return policy.otp;
    }

    private long verify(Auth a, String otp) {
        if (a.mfa() == null) throw Fault.invalid("尚未绑定验证器");
        return provider().check(a.name(), a.mfa(), otp, a.step(), Instant.now().getEpochSecond());
    }

    private Auth reauthenticate(LoginSessions.User user, String password) {
        Auth a = read("username", user.username());
        if (a == null
                || !a.enabled()
                || (a.password() != null && !policy.matches(password, a.password())))
            throw denied();
        return a;
    }

    void change(LoginSessions.User user, String before, String after) {
        Auth a = reauthenticate(user, before);
        if (a.password() == null) throw Fault.forbidden();
        if (before.equals(after)) throw Fault.invalid("新密码不能与当前密码相同");
        db.update(
                """
update cw_account set password_hash=?,must_change=false,version=version+1 where username=?
""",
                policy.encode(after, a.name()),
                a.name());
        accounts.revoke(a.name());
    }

    Enrollment start(LoginSessions.User user, String password) {
        if (user.mustChangePassword()) throw Fault.forbidden();
        Auth a = reauthenticate(user, password);
        if (a.mfa() != null) throw Fault.conflict("已绑定验证器，请勿重复绑定");
        byte[] seed = provider().generate();
        String secret = LoginOtp.base32(seed);
        db.update(
                """
update cw_login_session set pending_mfa=?,pending_until=clock_timestamp()+interval '5 minutes'
where id=?
""",
                provider().seal(a.name(), seed),
                user.id());
        return new Enrollment(
                secret,
                "otpauth://totp/CloudWeave:"
                        + a.name()
                        + "?secret="
                        + secret
                        + "&issuer=CloudWeave");
    }

    void confirm(LoginSessions.User user, String otp) {
        String encrypted =
                db
                        .query(
                                """
select pending_mfa from cw_login_session where id=? and pending_mfa is not null
and pending_until>clock_timestamp()
""",
                                (r, n) -> r.getString(1),
                                user.id())
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> Fault.conflict("绑定请求无效或已过期"));
        long step =
                provider()
                        .check(
                                user.username(),
                                encrypted,
                                otp,
                                null,
                                Instant.now().getEpochSecond());
        if (db.update(
                        """
update cw_account set mfa_secret=?,mfa_step=?,version=version+1 where username=?
and not must_change and mfa_secret is null
""",
                        encrypted,
                        step,
                        user.username())
                != 1) throw Fault.forbidden();
        accounts.revoke(user.username());
    }

    void disable(LoginSessions.User user, String password, String otp) {
        if (policy.required || !user.ready()) throw Fault.forbidden();
        verify(reauthenticate(user, password), otp);
        db.update(
                "update cw_account set mfa_secret=null,mfa_step=null,version=version+1 where"
                        + " username=?",
                user.username());
        accounts.revoke(user.username());
    }
}
