package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

@Service
class LoginEvents {
    record Event(Instant at, String username, String action, String target, boolean success) {}

    private final JdbcTemplate db;
    private final int attempts;

    LoginEvents(JdbcTemplate db, LoginPolicy policy) {
        this.db = db;
        attempts = policy.attempts;
    }

    void add(String who, String operation, String target, boolean success) {
        String name = who != null && who.matches("[a-z][a-z0-9._-]{2,47}") ? who : "anonymous";
        String safe = target != null && target.matches("[A-Za-z0-9/._-]{1,180}") ? target : "-";
        db.update(
                "insert into cw_identity_log(username,action,target,success) values(?,?,?,?)",
                name,
                operation,
                safe,
                success);
    }

    List<Event> recent(LoginSessions.User user) {
        return db.query(
                """
                select * from cw_identity_log where ? or username=? order by id desc limit 100
                """,
                (r, n) ->
                        new Event(
                                r.getTimestamp("at").toInstant(),
                                r.getString("username"),
                                r.getString("action"),
                                r.getString("target"),
                                r.getBoolean("success")),
                user.superAdmin(),
                user.username());
    }

    // Reserve an attempt before any expensive password or federation check. The reservation
    // commits independently of the request. Bound raw peer traffic as well as the principal.
    void reserve(String remote, String name) {
        consume("ip:" + remote, Math.max(60, attempts * 10));
        consume("id:" + name, attempts);
    }

    void clear(String name) {
        db.update("delete from cw_login_limit where bucket=?", Credential.digest("id:" + name));
    }

    private void consume(String bucket, int limit) {
        int used =
                db.queryForObject(
                        """
insert into cw_login_limit as c (bucket,window_end,attempts)
values(?,clock_timestamp()+interval '5 minutes',1)
on conflict(bucket) do update set
  attempts=case when c.window_end<=now() then 1 else c.attempts+1 end,
  window_end=case when c.window_end<=now() then now()+interval '5 minutes' else c.window_end end
returning attempts
""",
                        Integer.class,
                        Credential.digest(bucket));
        if (used > limit) throw new Fault(429, "LOGIN_LIMIT", "尝试过多，请在五分钟后重试");
    }
}
