package io.cloudweave.identity;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "cw.domain", havingValue = "studio")
record MemberPreviewClient(IdentityClient identities) implements PreviewMembers {
    @Override
    public Projection resolve(Actor owner, String member, long version) {
        return identities.preview(owner, member, version);
    }
}
