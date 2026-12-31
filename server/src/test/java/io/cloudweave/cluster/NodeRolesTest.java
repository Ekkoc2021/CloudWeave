package io.cloudweave.cluster;

import static io.cloudweave.cluster.NodeRoles.Role.*;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class NodeRolesTest {
    @Test void rolesMustBeExplicit() {
        assertThrows(IllegalStateException.class, () -> new NodeRoles(new MockEnvironment()));
        assertThrows(IllegalArgumentException.class, () -> new NodeRoles("ALL", NodeRoles.Lane.ALL));
        var node = new NodeRoles(new MockEnvironment().withProperty("cw.node.roles", "API,CONSOLE"));
        assertEquals(2, node.enabled().size());
        assertEquals(NodeRoles.Lane.ALL, node.lane());
        assertTrue(node.permits("/identity/status"));
        assertTrue(node.permits("/v1/runs/{id}"));
    }

    @Test void closedSurfacesAndInvalidConfigurations() {
        var node = new NodeRoles("API, RUN", NodeRoles.Lane.ONLINE);
        assertTrue(node.has(RUN));
        assertFalse(node.has(EVAL));
        assertFalse(node.permits("/admin/agents"));
        assertFalse(node.permits("/v10"));
        assertTrue(node.permits("/actuator/health/**"));
        var workers = new NodeRoles("ingest", NodeRoles.Lane.ALL);
        assertFalse(workers.permits("/v1/runs/{id}"));
        assertThrows(IllegalArgumentException.class, () -> new NodeRoles("RPUN", NodeRoles.Lane.ALL));
        assertThrows(IllegalArgumentException.class, () -> new NodeRoles("API", NodeRoles.Lane.ASSESSMENT));
        assertThrows(IllegalArgumentException.class, () -> new NodeRoles("", NodeRoles.Lane.ALL));
    }

    @Test void directDrainControlsDoNotOpenAnyOtherManagementEndpoints() {
        var api = new NodeRoles("API", NodeRoles.Lane.ALL);
        var worker = new NodeRoles("RUN", NodeRoles.Lane.ONLINE);
        assertTrue(api.permits("/admin/instance"));
        assertTrue(api.permits("/admin/instance/runtime"));
        assertFalse(api.permits("/admin/instance/extra"));
        assertFalse(api.permits("/admin/agents"));
        assertFalse(worker.permits("/admin/instance"));
    }

    @Test void rejectPartialBackendConfiguration() {
        assertThrows(IllegalArgumentException.class, () ->
                new ClusterRedis.Settings("redis", 6379, null, null, false, "test", true, 1, null));
        assertThrows(IllegalArgumentException.class, () ->
                new RocketSettings(true, "namesrv", "bad/prefix", false, 3, 10));
    }
}
