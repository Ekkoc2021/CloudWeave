package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.MemberProfile.Role;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

class WorkspaceDirectoryTest {
    private static final Rights LINE_RIGHTS =
            new Rights(
                    Set.of("desk"),
                    Set.of("manual/outage"),
                    Set.of("telco_lookup_ticket/WO-21", "lookup/region:west"));
    private static final Instant EXPIRY = Instant.parse("2039-02-01T00:00:00Z");

    private static Actor actor(Role role) {
        return WorkspaceAccess.projectActor(
                "line-a", "w.test", "mary", EXPIRY, role, LINE_RIGHTS, 3);
    }

    @Test
    void developerUsesExistingExactAgentDocumentAndObjectGuards() {
        var developer = actor(Role.DEVELOPER);
        assertThat(developer.user()).isEqualTo("u.mary");
        assertThat(developer.channel()).isEqualTo(MemberProfile.Channel.CONSOLE);
        assertThat(developer.delegable()).isFalse();
        assertThat(developer.validUntil()).isEqualTo(EXPIRY);
        assertThat(developer.maxInFlight()).isEqualTo(3);
        developer.edit("desk");
        assertThatThrownBy(() -> developer.edit("other")).isInstanceOf(Fault.class);
        assertThatThrownBy(developer::manage).isInstanceOf(Fault.class);
        assertThat(developer.canReadDocument("manual", "outage")).isTrue();
        assertThat(developer.canReadDocument("manual", "degraded")).isFalse();
        assertThat(developer.canCall("telco_lookup_ticket", "WO-21")).isTrue();
        assertThat(developer.canCall("telco_lookup_ticket", "WO-22")).isFalse();
        assertThat(developer.canCall("current_date", "")).isFalse();
        assertThatThrownBy(() -> actor(Role.VIEWER).edit("desk")).isInstanceOf(Fault.class);
    }

    @Test
    void adminCanManageButCannotBypassToolObjectGrants() {
        var admin = actor(Role.ADMIN);
        admin.manage();
        assertThatThrownBy(admin::own).isInstanceOf(Fault.class);
        assertThat(admin.canCall("telco_lookup_ticket", "WO-21")).isTrue();
        assertThat(admin.canCall("telco_lookup_ticket", "WO-22")).isFalse();
        assertThat(admin.canUse("any")).isTrue();
        var owner = actor(Role.OWNER);
        owner.own();
        assertThat(owner.canCall("telco_lookup_ticket", "WO-22")).isTrue();
    }

    @Test
    void consoleIdentityCannotBeManufacturedUsingTheApiMemberEditor() {
        var profile =
                new MemberProfile(
                        Role.VIEWER,
                        MemberProfile.Channel.CONSOLE,
                        true,
                        false,
                        1,
                        null,
                        null,
                        LINE_RIGHTS);
        assertThatThrownBy(profile::check).isInstanceOf(Fault.class);
    }

    @Test
    void customRolesCannotImpersonateOwnersOrAuthoriseWildcards() {
        WorkspaceDirectory.checkRole(role("DEVELOPER", LINE_RIGHTS, 1));
        for (String role : new String[] {"OWNER", "SUPER_ADMIN", "viewer", null}) {
            assertThatThrownBy(() -> WorkspaceDirectory.checkRole(role(role, LINE_RIGHTS, 1)))
                    .isInstanceOf(Fault.class);
        }
        var wildcard = new Rights(Set.of(), Set.of(), Set.of("lookup/*"));
        assertThatThrownBy(() -> WorkspaceDirectory.checkRole(role("ADMIN", wildcard, 2)))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> WorkspaceDirectory.checkRole(role("VIEWER", null, 2)))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> WorkspaceDirectory.checkRole(role("VIEWER", LINE_RIGHTS, 0)))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> WorkspaceDirectory.checkRole(role("VIEWER", LINE_RIGHTS, 1001)))
                .isInstanceOf(Fault.class);
    }

    private static WorkspaceDirectory.Role role(String base, Rights rights, int max) {
        return new WorkspaceDirectory.Role("line-a", "noc", "网络运维", base, rights, max, 0);
    }

    @Test
    void directoryImportsHaveUnambiguousBoundedPaths() {
        assertThat(WorkspaceDepartments.segments(" 总部 / 政企 / 专线 "))
                .containsExactly("总部", "政企", "专线");
        assertThat(WorkspaceDepartments.segments(null)).isEmpty();
        assertThat(WorkspaceDepartments.segments("")).isEmpty();
        for (String path :
                new String[] {
                    "a//b",
                    "a/../b",
                    "/a",
                    "a/",
                    "a/./b",
                    "a\nb",
                    "x".repeat(101),
                    "a/".repeat(32) + "x"
                }) {
            assertThatThrownBy(() -> WorkspaceDepartments.segments(path)).isInstanceOf(Fault.class);
        }
    }

    @Test
    void invalidVersionOrWrongTenantIsAConflictInsteadOfAnUpsert() {
        WorkspaceDirectory.changed(1);
        var error =
                org.junit.jupiter.api.Assertions.assertThrows(
                        Fault.class, () -> WorkspaceDirectory.changed(0));
        assertThat(error.status).isEqualTo(409);
    }
}
