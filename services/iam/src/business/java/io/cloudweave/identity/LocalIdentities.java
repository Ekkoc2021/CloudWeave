package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

@Service
public record LocalIdentities(
        Access bootstrap,
        MemberDirectory directory,
        EnterpriseTokens enterprise,
        LoginSessions sessions,
        WorkspaceDirectory workspaces, DelegationBindings bindings)
        implements Identities,
                org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector {
    @Override
    public OAuth2AuthenticatedPrincipal introspect(String token) {
        return authenticate(token);
    }

    @Override
    public void bind(Actor actor, UUID run, UUID release) {
        bindings.bind(actor, run, release);
    }

    OAuth2AuthenticatedPrincipal authenticate(String token) {
        try {
            if (token.startsWith("cw8_p_")) {
                var actor = sessions.ticket(token);
                return new DefaultOAuth2AuthenticatedPrincipal(
                        actor.user(),
                        Map.of("actor", actor),
                        actor.role() == MemberProfile.Role.REVIEWER
                                ? List.of(new SimpleGrantedAuthority(REVIEW_ONLY))
                                : List.of());
            }
            if (token.startsWith("cw8_s_")) throw LoginSessions.invalid();
            var principal = existing(token);
            Actor actor = principal.getAttribute("actor");
            workspaces.requireEnabled(actor.project());
            return principal;
        } catch (Fault | org.springframework.dao.DataAccessException unavailable) {
            throw LoginSessions.invalid();
        }
    }

    private OAuth2AuthenticatedPrincipal existing(String token) {
        if (!token.startsWith("cw8_")) {
            try {
                return bootstrap.authenticate(token);
            } catch (BadOpaqueTokenException ignored) {
                /* Try signed enterprise tokens only. */
            }
        }
        Optional<Actor> resolved;
        try {
            resolved =
                    token.matches("cw8_[md]_[A-Za-z0-9_-]{43}")
                            ? directory.token(token)
                            : enterprise.verify(token).flatMap(directory::enterprise);
        } catch (org.springframework.dao.DataAccessException unavailable) {
            throw new BadOpaqueTokenException("Identity store unavailable");
        }
        var a = resolved.orElseThrow(() -> new BadOpaqueTokenException("Invalid token"));
        return new DefaultOAuth2AuthenticatedPrincipal(a.user(), Map.of("actor", a), List.of());
    }

    public Actor resolve(String project, String client, String user, Instant until) {
        if (client.startsWith("w.") && !bootstrap.reserved(project, user))
            return sessions.current(project, client, user);
        workspaces.requireEnabled(project);
        if (!client.startsWith("m.") && !client.startsWith("d."))
            return bootstrap.resolve(project, client, user);
        if (until == null || !until.isAfter(Instant.now())) throw Fault.forbidden();
        return directory.current(project, client, user, until).orElseThrow(Fault::forbidden);
    }

    public void fresh(Actor a) {
        // Trusted application jobs can use a project system Actor without a client credential.
        if (a.channel() == MemberProfile.Channel.BOOTSTRAP) workspaces.requireEnabled(a.project());
        else resolve(a.project(), a.client(), a.user(), a.validUntil());
    }
}
