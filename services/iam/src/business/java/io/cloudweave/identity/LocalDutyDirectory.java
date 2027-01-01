package io.cloudweave.identity;

import com.fasterxml.jackson.annotation.JsonIgnore;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public final class LocalDutyDirectory implements DutyDirectory {
    public record Candidate(
            String username, String displayName, String role, @JsonIgnore Actor subject) {}

    private final WorkspaceAccess access;
    private final Access bootstrap;
    private final JdbcTemplate db;

    private final boolean requireMfa;

    LocalDutyDirectory(JdbcTemplate db, Json json, Access bootstrap, LoginPolicy policy) {
        this.requireMfa = policy.required;
        this.db = db;
        this.access = new WorkspaceAccess(db, json);
        this.bootstrap = bootstrap;
    }

    public List<Candidate> candidates(String project) {
        return access.duty(project, null, requireMfa).stream().filter(this::available).toList();
    }

    public Optional<Actor> lookup(String project, String user) {
        if (user == null) return Optional.empty();
        return access.duty(project, user, requireMfa).stream()
                .filter(this::available)
                .map(Candidate::subject)
                .findFirst();
    }

    private boolean available(Candidate c) {
        return !bootstrap.reserved(c.subject().project(), c.subject().user());
    }

    // Same lock order as offboarding: accounts before the roster.
    public void lockAccounts(Collection<String> users) {
        for (String name : new TreeSet<>(users)) {
            if (db.queryForList(
                            "select username from cw_account where username=? and enabled for"
                                    + " share",
                            String.class,
                            name)
                    .isEmpty()) throw Fault.conflict("值班账号已失效，请刷新");
        }
    }

    public String username(Actor actor) {
        if (actor.channel() != MemberProfile.Channel.CONSOLE) return null;
        return db
                .queryForList(
                        """
select s.username from cw_console_ticket k join cw_login_session s on s.id=k.session_id
where k.project=? and k.id=? and s.expires_at>clock_timestamp()
""",
                        String.class,
                        actor.project(),
                        UUID.fromString(actor.client().substring(2)))
                .stream()
                .findFirst()
                .orElseThrow(Fault::forbidden);
    }
}
