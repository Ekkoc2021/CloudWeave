package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.Subject;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.resource.introspection.*;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
@ConditionalOnExpression("'${cw.domain}' != 'iam'")
public class IdentityClient implements OpaqueTokenIntrospector {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 9000, url = "${cw.rpc.iam:}")
    private io.cloudweave.domain.v1.Identity identityStub;

    private final Channel channel;

    public IdentityClient(Channel channel) {
        this.channel = channel;
    }

    // Actor.rights is hidden on the public API. Preserve it across the trusted identity boundary.
    record Granted(Actor actor, Rights rights) {
        static Granted from(Actor actor) {
            return new Granted(actor, actor.rights());
        }

        Actor restore() {
            return new Actor(actor.project(), actor.client(), actor.user(), actor.admin(), actor.agents(),
                    actor.knowledge(), actor.role(), actor.channel(), actor.delegable(),
                    actor.maxInFlight(), actor.validUntil(), rights);
        }
    }

    public Actor resolve(Subject subject) {
        return channel.read(identityStub.resolve(channel.request("iam.resolve", subject)), Granted.class).restore();
    }

    @Override
    public OAuth2AuthenticatedPrincipal introspect(String token) {
        try {
            var a = channel.read(identityStub.authenticate(channel.request("iam.authenticate", token)), Granted.class)
                    .restore();
            return new DefaultOAuth2AuthenticatedPrincipal(a.user(), Map.of("actor", a),
                    a.role() == MemberProfile.Role.REVIEWER
                            ? List.of(new SimpleGrantedAuthority(Identities.REVIEW_ONLY)) : List.of());
        } catch (Fault ex) {
            if (ex.status >= 500) throw new OAuth2IntrospectionException("Identity unavailable");
            throw new BadOpaqueTokenException("Identity rejected");
        } catch (RuntimeException unavailable) {
            for (Throwable error = unavailable; error != null; error = error.getCause()) {
                org.slf4j.LoggerFactory.getLogger(IdentityClient.class).warn(
                        "Identity service failure {} at {}", error.getClass().getName(),
                        error.getStackTrace().length == 0 ? "-" : error.getStackTrace()[0]);
            }
            throw new OAuth2IntrospectionException("Identity unavailable");
        }
    }
}
