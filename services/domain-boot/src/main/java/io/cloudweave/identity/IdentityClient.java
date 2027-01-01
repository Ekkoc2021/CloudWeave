package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.Subject;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.resource.introspection.*;
import org.springframework.stereotype.Component;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.*;

@Component
@ConditionalOnExpression("'${cw.domain}' != 'iam'")
public class IdentityClient implements OpaqueTokenIntrospector, Identities, DutyDirectory {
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
    public Actor resolve(String project, String client, String user, Instant until) {
        return resolve(new Subject(project, client, user, until));
    }

    @Override
    public void fresh(Actor actor) {
        if (actor.channel() == MemberProfile.Channel.BOOTSTRAP) {
            // Only internal system jobs may have a synthetic bootstrap client.
            channel.read(identityStub.fresh(channel.request("iam.fresh", actor.project())), Boolean.class);
        } else {
            resolve(Subject.of(actor));
        }
    }

    @Override
    public Optional<Actor> lookup(String project, String username) {
        var query = new IdentityMessages.Duty(project, username);
        var response = identityStub.duty(channel.request("iam.duty", query));
        return Optional.ofNullable(channel.read(response, IdentityMessages.Candidate.class).grant())
                .map(Granted::restore);
    }

    PreviewMembers.Projection preview(Actor owner, String member, long version) {
        var query = new IdentityMessages.Preview(Subject.of(owner), member, version);
        var response = identityStub.preview(channel.request("iam.preview", query));
        var value = channel.read(response, IdentityMessages.Projection.class);
        return new PreviewMembers.Projection(value.subject(), value.grant().restore());
    }

    @Override
    public void bind(Actor actor, UUID run, UUID release) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("Delegation requires an admission transaction");
        var command = new IdentityMessages.Binding(Subject.of(actor), run, release);
        // Register before RPC. A lost response may have committed on the IAM side.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) return;
                try {
                    channel.read(identityStub.unbind(channel.request("iam.unbind", command)), Boolean.class);
                } catch (RuntimeException failure) {
                    // Keep the grant bound when the outcome is uncertain, rather than risking two runs.
                    org.slf4j.LoggerFactory.getLogger(IdentityClient.class)
                            .error("Delegation rollback unresolved run={} cause={}", run,
                                    failure.getClass().getSimpleName());
                }
            }
        });
        channel.read(identityStub.bind(channel.request("iam.bind", command)), Boolean.class);
    }

    void append(IdentityMessages.Entry entry) {
        channel.read(identityStub.audit(channel.request("iam.audit", entry)), Boolean.class);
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
