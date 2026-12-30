package io.cloudweave.identity;

import com.fasterxml.jackson.annotation.JsonIgnore;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.MemberProfile.Channel;
import io.cloudweave.identity.MemberProfile.Role;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/** Only project owners may inspect member grants. Never expose a token, scope ID or IdP mapping. */
@Service
public record PreviewMembers(MemberDirectory members, Identities identities) {
    public enum CredentialState {
        DISABLED, NO_KEY, EXPIRED, KEY_ACTIVE, IDP_REQUIRED
    }

    public record Subject(
            String member, long version, Role role, Channel channel, CredentialState credential) {}

    public record Projection(Subject subject, @JsonIgnore Actor actor) {}

    public List<Subject> list(Actor owner) {
        owner.own();
        identities.fresh(owner);
        return members.list(owner.project()).stream().map(PreviewMembers::summary).toList();
    }

    public Projection resolve(Actor owner, String member, long expectedVersion) {
        owner.own();
        identities.fresh(owner);
        var row = members.get(owner.project(), Json.key(member));
        if (row.version() != expectedVersion) throw Fault.conflict("成员授权已变更，请刷新后重新预演");
        var profile = row.profile();
        profile.check();
        var rights = profile.rights();
        // This is a policy projection, never an authenticated principal. It intentionally has
        // neither a resolvable client epoch nor a usable expiration, even for an active key.
        var actor = new Actor(
                owner.project(), "preview", row.member(), profile.role() == Role.ADMIN,
                rights.agents(), rights.libraries(), profile.role(), profile.channel(),
                false, profile.maxInFlight(), Instant.EPOCH, rights);
        var subject = summary(row);
        if (subject.credential() == CredentialState.KEY_ACTIVE
                && members.current(row.project(), "m." + row.scopeId(), row.member(), null).isEmpty())
            subject = new Subject(row.member(), row.version(), profile.role(), profile.channel(),
                    CredentialState.EXPIRED);
        return new Projection(subject, actor);
    }

    static Subject summary(MemberDirectory.Member row) {
        var profile = row.profile();
        CredentialState state;
        if (!profile.enabled()) state = CredentialState.DISABLED;
        else if (profile.channel() == Channel.ENTERPRISE) state = CredentialState.IDP_REQUIRED;
        else if (row.validUntil() == null) state = CredentialState.NO_KEY;
        else if (!row.validUntil().isAfter(Instant.now())) state = CredentialState.EXPIRED;
        else state = CredentialState.KEY_ACTIVE;
        return new Subject(row.member(), row.version(), profile.role(), profile.channel(), state);
    }
}
