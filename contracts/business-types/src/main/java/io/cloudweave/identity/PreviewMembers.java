package io.cloudweave.identity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.cloudweave.identity.MemberProfile.*;

/** An inspection result cannot be authenticated as the inspected member. */
public interface PreviewMembers {
    public enum CredentialState {
        DISABLED, NO_KEY, EXPIRED, KEY_ACTIVE, IDP_REQUIRED
    }

    public record Subject(
            String member, long version, Role role, Channel channel, CredentialState credential) {}

    public record Projection(Subject subject, @JsonIgnore Actor actor) {}

    Projection resolve(Actor owner, String member, long expectedVersion);
}
