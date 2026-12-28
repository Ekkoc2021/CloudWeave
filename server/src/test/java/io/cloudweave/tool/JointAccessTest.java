package io.cloudweave.tool;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class JointAccessTest {
    final Json json = new Json(new ObjectMapper());
    final JsonNode remote =
            ContractSchema.parse(
                    """
{"inputSchema":{"type":"object","required":["zones"],"properties":{"zones":{"type":"array","items":{"type":"string"}}}}}
""");
    final JsonNode pinned = JointAccess.pin(remote, Map.of("zone", "/zones/*"), json);
    final Actor actor =
            new Actor(
                    "team",
                    "demo",
                    "u",
                    false,
                    Set.of(),
                    Set.of(),
                    MemberProfile.Role.VIEWER,
                    MemberProfile.Channel.KEY,
                    false,
                    2,
                    null,
                    new Rights(
                            Set.of(),
                            Set.of(),
                            Set.of("orders/zone:west", "orders/account:east", "orders/east")));

    @Test
    void checksEveryElementWithoutCrossDimensionReuse() {
        actor.rights().check();
        for (String denied : List.of("[]", "[\"west\",\"east\"]", "[null]", "[\"\"]")) {
            assertThat(
                            JointAccess.allows(
                                    actor,
                                    "orders",
                                    pinned,
                                    ContractSchema.parse("{\"zones\":" + denied + "}")))
                    .isFalse();
        }
        assertThat(
                        JointAccess.allows(
                                actor,
                                "orders",
                                pinned,
                                ContractSchema.parse("{\"zones\":[\"west\"]}")))
                .isTrue();
    }

    @Test
    void pinningIsReversibleAndRejectsPartialPaths() {
        assertThat(JointAccess.remote(pinned)).isEqualTo(remote);
        assertThat(remote.has("cwJoint")).isFalse();
        for (String path : List.of("/other", "/zones", "/zones/*/notThere"))
            assertThatThrownBy(() -> JointAccess.pin(remote, Map.of("region", path), json))
                    .isInstanceOf(Fault.class);
    }

    @Test
    void deploymentRejectsUnboundOperation() {
        var j = new EnterpriseSettings.Joint("team", "unknown", Map.of("region", "/regions/*"));
        assertThatThrownBy(() -> new EnterpriseSettings(null, null, List.of(j)))
                .isInstanceOf(Fault.class);
    }
}
