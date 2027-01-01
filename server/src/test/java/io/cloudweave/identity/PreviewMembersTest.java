package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.MemberProfile.Channel;
import io.cloudweave.identity.MemberProfile.Role;
import io.cloudweave.identity.PreviewMembers.CredentialState;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

class PreviewMembersTest {
    private PreviewMembers.Subject summary(boolean enabled, Channel channel, Instant expires) {
        var rights = new Rights(Set.of("internal"), Set.of(), Set.of());
        var profile = new MemberProfile(Role.VIEWER, channel, enabled, false, 1,
                "hidden-client", "hidden-subject", rights);
        var member = new MemberDirectory.Member("line", "person", 9, UUID.randomUUID(), profile, expires);
        return LocalPreviewMembers.summary(member);
    }

    @Test
    void memberListDoesNotDiscloseIdpBindingsOrGrants() {
        var row = summary(true, Channel.ENTERPRISE, null);
        assertThat(row.credential()).isEqualTo(CredentialState.IDP_REQUIRED);
        assertThat(row.toString()).doesNotContain("hidden-client", "hidden-subject", "internal");
    }

    @Test
    void disabledMissingAndExpiredKeysAreDistinct() {
        assertThat(summary(true, Channel.KEY, null).credential()).isEqualTo(CredentialState.NO_KEY);
        assertThat(summary(true, Channel.KEY, Instant.EPOCH).credential())
                .isEqualTo(CredentialState.EXPIRED);
        assertThat(summary(false, Channel.KEY, Instant.MAX).credential())
                .isEqualTo(CredentialState.DISABLED);
        assertThat(summary(true, Channel.KEY, Instant.MAX).credential())
                .isEqualTo(CredentialState.KEY_ACTIVE);
    }

    @Test
    void ownerCheckPrecedesAnyDirectoryLookup() {
        var service = new LocalPreviewMembers(null, null);
        var viewer = new Actor("line", "console", "viewer", false, Set.of(), Set.of());
        assertThatThrownBy(() -> service.list(viewer)).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> service.resolve(viewer, "unknown", 1)).isInstanceOf(Fault.class);
    }
}
