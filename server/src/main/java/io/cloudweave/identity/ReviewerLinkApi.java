package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/** Join two proven logins to one approval subject. Never import permissions from the API key. */
@RestController
final class ReviewerLinkApi {
    record Proof(String project, long version, String token) {
        @Override
        public String toString() {
            return "Proof[redacted]";
        }
    }

    private final LoginActions actions;
    private final LoginEvents events;
    private final WorkspaceDirectory spaces;
    private final MemberDirectory members;
    private final JdbcTemplate db;

    ReviewerLinkApi(
            LoginActions actions,
            LoginEvents events,
            WorkspaceDirectory spaces,
            MemberDirectory members,
            JdbcTemplate db) {
        this.actions = actions;
        this.events = events;
        this.spaces = spaces;
        this.members = members;
        this.db = db;
    }

    @PostMapping("/identity/link-reviewer")
    Object link(
            @SignedIn LoginSessions.User user,
            @RequestBody Proof proof,
            HttpServletRequest request) {
        return verify(user, proof, request, true);
    }

    @PostMapping("/identity/link-personal-key")
    Object personal(
            @SignedIn LoginSessions.User user,
            @RequestBody Proof proof,
            HttpServletRequest request) {
        return verify(user, proof, request, false);
    }

    private Object verify(
            LoginSessions.User user, Proof proof, HttpServletRequest request, boolean reviewer) {
        if (user.superAdmin() || !user.ready()) throw Fault.forbidden();
        var project = Json.key(proof.project());
        var bucket = "link:" + user.username();
        events.reserve(request.getRemoteAddr(), bucket);
        var result =
                actions.change(
                        user,
                        reviewer ? "LINK_REVIEWER" : "LINK_PERSONAL",
                        project,
                        () -> {
                            spaces.lockProject(project);
                            spaces.requireEnabled(project);
                            if (proof.token() == null
                                    || !proof.token().matches("cw8_m_[A-Za-z0-9_-]{43}"))
                                throw Fault.forbidden();
                            db.queryForList(
                                    "select member from cw_member where project=? and member=? for"
                                            + " share",
                                    String.class,
                                    project,
                                    user.username());
                            var key = members.token(proof.token()).orElseThrow(Fault::forbidden);
                            if (key.channel() != MemberProfile.Channel.KEY
                                    || (reviewer && key.role() != MemberProfile.Role.ADMIN)
                                    || !project.equals(key.project())
                                    || !user.username().equals(key.user())) throw Fault.forbidden();
                            if (!reviewer) {
                                WorkspaceDirectory.changed(
                                        db.update(
                                                """
insert into cw_personal_key(project,member,username)
select project,username,username from cw_space_grant
where username=? and project=? and enabled and review_member is null
on conflict do nothing
""",
                                                user.username(),
                                                project));
                                return LoginActions.OK;
                            }
                            WorkspaceDirectory.changed(
                                    db.update(
                                            """
update cw_space_grant g set review_member=g.username,version=g.version+1
from cw_space_role r,cw_member m
where g.project=? and g.username=? and g.enabled and g.version=? and g.review_member is null
and r.project=g.project and r.role_key=g.custom_key and r.base_role='REVIEWER'
and m.project=g.project and m.member=g.username
and m.profile->'rights'->'objects' @> (r.rights->'objects')
""",
                                            project,
                                            user.username(),
                                            proof.version()));
                            LoginSessions.invalidateMember(db, project, user.username());
                            return LoginActions.OK;
                        });
        events.clear(bucket);
        return result;
    }
}
