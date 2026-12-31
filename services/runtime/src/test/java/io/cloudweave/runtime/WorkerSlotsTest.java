package io.cloudweave.runtime;

import io.cloudweave.cluster.NodeRoles.Lane;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkerSlotsTest {
    @Test void assessmentCannotBorrowAnOnlinePermit() {
        var split = Worker.partition(Lane.ALL, 4, 1);
        assertEquals(Lane.ONLINE, split.getFirst().lane());
        assertEquals(Lane.ASSESSMENT, split.getLast().lane());
        assertTrue(split.getLast().capacity().tryAcquire());
        assertFalse(split.getLast().capacity().tryAcquire());
        assertTrue(split.getFirst().capacity().tryAcquire(3));
        assertFalse(split.getFirst().capacity().tryAcquire());
    }

    @Test void existingNodesKeepTheirDedicatedQueue() {
        for (var lane : Lane.values()) {
            var slots = Worker.partition(lane, 2, 0);
            assertEquals(1, slots.size());
            assertEquals(lane, slots.getFirst().lane());
            assertEquals(2, slots.getFirst().capacity().availablePermits());
        }
    }

    @Test void invalidPartitionCannotDisableOnlineProcessing() {
        assertThrows(IllegalArgumentException.class, () -> Worker.partition(Lane.ALL, 2, 2));
        assertThrows(IllegalArgumentException.class, () -> Worker.partition(Lane.ALL, 2, -1));
        assertThrows(IllegalArgumentException.class, () -> Worker.partition(Lane.ONLINE, 2, 1));
    }
}
