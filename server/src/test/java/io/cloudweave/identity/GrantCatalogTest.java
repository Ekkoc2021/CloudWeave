package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.stream.*;
import static org.junit.jupiter.api.Assertions.*;

class GrantCatalogTest {
    @Test
    void unpublishedAndMissingAreBothIneligibleForTaskDelegation() {
        UUID release = UUID.randomUUID();
        var batch = new GrantCatalog.Batch(Map.of("desk", new GrantCatalog.Published(release, 2),
                "paused", new GrantCatalog.Published(null, 3)));
        assertEquals(release, batch.active("desk").orElseThrow());
        assertTrue(batch.active("paused").isEmpty());
        assertTrue(batch.active("missing").isEmpty());
    }

    @Test
    void projectAndBatchMustBeBounded() {
        var names = IntStream.range(0, 502).mapToObj(Integer::toString).collect(Collectors.toSet());
        assertThrows(Fault.class, () -> new GrantCatalog.Request("line", names));
        assertThrows(Fault.class, () -> new GrantCatalog.Request(" ", Set.of("desk")));
        names.remove("0");
        assertEquals(501, new GrantCatalog.Request("line", names).keys().size());
    }
}
