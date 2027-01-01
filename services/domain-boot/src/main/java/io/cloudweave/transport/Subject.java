package io.cloudweave.transport;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.identity.MemberProfile;
import io.cloudweave.identity.Rights;

import java.time.Instant;

/** Live callers travel as identifiers. The owner preview is accepted only by explicit read-only validators. */
public record Subject(String project, String client, String user, Instant until, Preview preview) {
    public record Preview(MemberProfile.Role role, MemberProfile.Channel channel, int maxInFlight, Rights rights) {}

    public Subject(String project, String client, String user, Instant until) {
        this(project, client, user, until, null);
    }

    public static Subject of(Actor actor) {
        Preview projection = "preview".equals(actor.client()) && Instant.EPOCH.equals(actor.validUntil())
                ? new Preview(actor.role(), actor.channel(), actor.maxInFlight(), actor.rights()) : null;
        return new Subject(actor.project(), actor.client(), actor.user(), actor.validUntil(), projection);
    }

    public Actor resolve(Identities identities) {
        if (preview != null || ("preview".equals(client) && Instant.EPOCH.equals(until))) throw Fault.forbidden();
        return identities.resolve(project, client, user, until);
    }

    public Actor readOnly(Identities identities) {
        if (preview == null) return resolve(identities);
        if (!"preview".equals(client) || !Instant.EPOCH.equals(until)
                || preview.role() == null || preview.role() == MemberProfile.Role.OWNER
                || preview.role() == MemberProfile.Role.REVIEWER
                || (preview.channel() != MemberProfile.Channel.KEY
                        && preview.channel() != MemberProfile.Channel.ENTERPRISE)) throw Fault.forbidden();
        preview.rights().check();
        return new Actor(project, client, user, preview.role() == MemberProfile.Role.ADMIN,
                preview.rights().agents(), preview.rights().libraries(), preview.role(), preview.channel(),
                false, preview.maxInFlight(), Instant.EPOCH, preview.rights());
    }
}
