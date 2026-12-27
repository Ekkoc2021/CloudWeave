package io.cloudweave.production;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile.Channel;
import io.cloudweave.production.LaunchPolicy.*;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.*;

class LaunchPolicyTest {
    private static final Route DEFAULT = new Route(Channel.BOOTSTRAP, null, null, "general");
    private static final Route TEAM = new Route(Channel.BOOTSTRAP, "office", null, "office-app");
    private static final Route PEER = new Route(Channel.BOOTSTRAP, null, "ann", "direct-app");

    private static Actor actor(String user) {
        return new Actor("line-a", "api", user, false, Set.of("general"), Set.of());
    }

    private static LaunchPolicy policy(Route... routes) {
        var p = LaunchPolicy.defaults();
        return new LaunchPolicy(
                p.libraries(),
                p.skills(),
                p.evidence(),
                p.mcp(),
                Map.of("ann", "office", "bob", "office"),
                List.of(routes));
    }

    @Test
    void precedenceDoesNotDependOnConfigurationOrder() {
        for (var p : List.of(policy(PEER, TEAM, DEFAULT), policy(DEFAULT, TEAM, PEER))) {
            p.check();
            assertThat(p.destination(actor("ann"))).isEqualTo("direct-app");
            assertThat(p.destination(actor("bob"))).isEqualTo("office-app");
            assertThat(p.destination(actor("eve"))).isEqualTo("general");
            assertThat(actor("ann").canUse("direct-app")).isFalse();
        }
    }

    @Test
    void otherCredentialChannelsCannotUseTheDefault() {
        var p = policy(new Route(Channel.KEY, null, null, "general"));
        assertThatThrownBy(() -> p.destination(actor("ann"))).isInstanceOf(Fault.class);
    }

    @Test
    void duplicateTargetsAndUndefinedGroupsAreRejected() {
        for (var bad :
                List.of(
                        policy(PEER, new Route(Channel.BOOTSTRAP, null, "ann", "second")),
                        policy(new Route(Channel.KEY, "missing", null, "first")),
                        policy(new Route(Channel.KEY, "office", "ann", "second"))))
            assertThatThrownBy(bad::check).isInstanceOf(Fault.class);
    }

    @Test
    void storageUsesExactDecimalBytes() {
        assertThat(new LibraryLimit(1, 1, new BigDecimal("1.001")).bytes()).isEqualTo(1001000L);
        assertThat(new LibraryLimit(1, 1, new BigDecimal("0.001")).bytes()).isEqualTo(1000L);
    }

    @Test
    void projectWithNoRulesDoesNotRoute() {
        assertThatThrownBy(() -> LaunchPolicy.defaults().destination(actor("ann")))
                .isInstanceOf(Fault.class);
    }
}
