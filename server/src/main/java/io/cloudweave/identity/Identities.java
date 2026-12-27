package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

@Service
public record Identities(Access bootstrap, MemberDirectory directory, EnterpriseTokens enterprise) {
    OAuth2AuthenticatedPrincipal authenticate(String token) {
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
        if (!client.startsWith("m.") && !client.startsWith("d."))
            return bootstrap.resolve(project, client, user);
        if (until == null || !until.isAfter(Instant.now())) throw Fault.forbidden();
        return directory.current(project, client, user, until).orElseThrow(Fault::forbidden);
    }

    public void fresh(Actor a) {
        if (a.channel() != MemberProfile.Channel.BOOTSTRAP)
            resolve(a.project(), a.client(), a.user(), a.validUntil());
    }
}
