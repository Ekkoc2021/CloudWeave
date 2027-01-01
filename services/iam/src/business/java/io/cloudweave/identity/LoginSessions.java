package io.cloudweave.identity;

import io.cloudweave.common.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.stereotype.Service;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Service
class LoginSessions {
    record User(
            UUID id,
            String username,
            boolean superAdmin,
            Instant expiresAt,
            boolean mustChangePassword,
            boolean mustEnroll) {
        boolean ready() {
            return !mustChangePassword && !mustEnroll;
        }
    }

    record Session(
            UUID id, String username, Instant createdAt, Instant expiresAt, boolean current) {}

    record Login(
            String token,
            Instant expiresAt,
            String username,
            boolean superAdmin,
            boolean mustChangePassword,
            boolean mustEnroll) {
        @Override
        public String toString() {
            return "Login[redacted]";
        }
    }

    record Ticket(String token, Instant expiresAt) {
        @Override
        public String toString() {
            return "Ticket[redacted]";
        }
    }

    private final JdbcTemplate db;
    private final LoginPolicy policy;
    private final Access access;
    private final WorkspaceDirectory spaces;

    LoginSessions(JdbcTemplate db, LoginPolicy policy, Access access, WorkspaceDirectory spaces) {
        this.db = db;
        this.policy = policy;
        this.access = access;
        this.spaces = spaces;
    }

    private static String token(String type) {
        return "cw8_" + type + "_" + Credential.generate(false).substring(6);
    }

    Login issue(String name, boolean admin, boolean change, boolean hasOtp) {
        String token = token("s");
        db.update("delete from cw_login_session where expires_at<=clock_timestamp()");
        db.update("delete from cw_login_limit where window_end<now()");
        Instant expiry =
                db.queryForObject(
                                """
insert into cw_login_session(id,username,token_hash,expires_at)
values(?,?,?,clock_timestamp()+make_interval(hours=>?)) returning expires_at
""",
                                Timestamp.class,
                                UUID.randomUUID(),
                                name,
                                Credential.digest(token),
                                policy.hours)
                        .toInstant();
        return new Login(token, expiry, name, admin, change, policy.required && !hasOtp);
    }

    private User map(ResultSet r, int n) throws SQLException {
        return new User(
                r.getObject("id", UUID.class),
                r.getString("username"),
                r.getBoolean("super_admin"),
                r.getTimestamp("expires_at").toInstant(),
                r.getBoolean("must_change"),
                policy.required && r.getString("mfa_secret") == null);
    }

    private static final String ACTIVE =
            """
            select s.id,s.username,a.super_admin,s.expires_at,a.must_change,a.mfa_secret
            from cw_login_session s join cw_account a using(username)
            where a.enabled and s.expires_at>clock_timestamp()
            """;

    OAuth2AuthenticatedPrincipal authenticate(String token) {
        if (!token.matches("cw8_s_[A-Za-z0-9_-]{43}")) throw invalid();
        User user =
                db
                        .query(ACTIVE + " and s.token_hash=?", this::map, Credential.digest(token))
                        .stream()
                        .findFirst()
                        .orElseThrow(LoginSessions::invalid);
        List<org.springframework.security.core.GrantedAuthority> roles = new ArrayList<>();
        if (user.ready()) {
            roles.add(new SimpleGrantedAuthority("CONSOLE"));
            if (user.superAdmin()) roles.add(new SimpleGrantedAuthority("SUPER_ADMIN"));
        } else roles.add(new SimpleGrantedAuthority("ENROLL"));
        return new DefaultOAuth2AuthenticatedPrincipal(
                user.username(), Map.of("user", user), roles);
    }

    static BadOpaqueTokenException invalid() {
        return new BadOpaqueTokenException("Invalid console session");
    }

    // Lock account before session. A concurrent disable/reset takes the same order.
    // Serialize cross-admin changes before locking either administrator's session.
    void guardLeadership() {
        if (db.queryForList("select singleton from cw_install for update", Boolean.class).isEmpty())
            throw Fault.forbidden();
    }

    void guard(User user) {
        db.queryForList(
                "select username from cw_account where username=? for no key update",
                String.class,
                user.username());
        User current =
                db.query(ACTIVE + " and s.id=? for update of s", this::map, user.id()).stream()
                        .findFirst()
                        .orElseThrow(Fault::forbidden);
        if (!current.equals(user)) throw Fault.forbidden();
    }

    List<Session> list(User user) {
        return db.query(
                """
                select * from cw_login_session where expires_at>now() and (? or username=?)
                order by (id=?) desc,created_at desc
                """,
                (r, n) ->
                        new Session(
                                r.getObject("id", UUID.class),
                                r.getString("username"),
                                r.getTimestamp("created_at").toInstant(),
                                r.getTimestamp("expires_at").toInstant(),
                                user.id().equals(r.getObject("id", UUID.class))),
                user.superAdmin(),
                user.username(),
                user.id());
    }

    void revoke(User user, UUID id) {
        if (db.update(
                        "delete from cw_login_session where id=? and (? or username=?)",
                        id,
                        user.superAdmin(),
                        user.username())
                != 1) throw Fault.missing();
    }

    Ticket enter(User user, String project) {
        if (!user.ready() || access.reserved(Json.key(project), "u." + user.username()))
            throw Fault.forbidden();
        String bearer = token("p");
        UUID id = UUID.randomUUID();
        spaces.actor(user.username(), user.superAdmin(), project, "w." + id, user.expiresAt());
        // Re-opening the same project in this session rotates its credential, retaining its scope.
        db.update(
                """
                insert into cw_console_ticket(id,session_id,project,token_hash) values(?,?,?,?)
                on conflict (session_id,project) do update set token_hash=excluded.token_hash
                """,
                id,
                user.id(),
                project,
                Credential.digest(bearer));
        return new Ticket(bearer, user.expiresAt());
    }

    static void invalidateProject(JdbcTemplate db, String project) {
        db.update("delete from cw_console_ticket where project=?", project);
    }

    static void invalidateRole(JdbcTemplate db, String project, String role) {
        db.update(
                """
                delete from cw_console_ticket t using cw_login_session s, cw_space_grant g
                where t.session_id=s.id and t.project=? and g.project=t.project
                and g.username=s.username and g.role_key=?
                """,
                project,
                role);
    }

    static void invalidateMember(JdbcTemplate db, String project, String name) {
        db.update(
                """
                delete from cw_console_ticket t using cw_login_session s
                where t.session_id=s.id and t.project=? and s.username=?
                """,
                project,
                name);
    }

    void leave(Actor actor) {
        if (actor.channel() != MemberProfile.Channel.CONSOLE) throw Fault.forbidden();
        db.update(
                "delete from cw_console_ticket where id=?",
                UUID.fromString(actor.client().substring(2)));
    }

    public Actor ticket(String raw) {
        if (!raw.matches("cw8_p_[A-Za-z0-9_-]{43}")) throw Fault.forbidden();
        return ticket(null, Credential.digest(raw));
    }

    public Actor current(String project, String client, String username) {
        if (!client.matches("w[.][a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw Fault.forbidden();
        Actor a = ticket(UUID.fromString(client.substring(2)), null);
        if (!a.project().equals(project) || !a.user().equals(username)) throw Fault.forbidden();
        return a;
    }

    private Actor ticket(UUID id, String digest) {
        Actor actor = spaces.resolveTicket(id, digest, policy.required);
        if (access.reserved(actor.project(), actor.user())) throw Fault.forbidden();
        return actor;
    }
}
