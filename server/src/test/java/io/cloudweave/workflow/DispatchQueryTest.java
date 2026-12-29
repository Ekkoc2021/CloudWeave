package io.cloudweave.workflow;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.workflow.DispatchLedger.Query;

import org.junit.jupiter.api.Test;

import java.util.*;

class DispatchQueryTest {
    @Test
    void stateAndPageBoundariesAreValidatedEvenWithoutADatabase() {
        for (var invalid :
                List.of(
                        Map.of("state", "OTHER"),
                        Map.of("offset", "101"),
                        Map.of("limit", "0"),
                        Map.of("limit", "101"),
                        Map.of("limit", "x"),
                        Map.of("cursor", "ALL.bad"),
                        Map.of("cursor", "ALL." + "x".repeat(36)),
                        Map.of("state", "MANUAL", "cursor", "ALL." + UUID.randomUUID()))) {
            assertEquals(400, assertThrows(Fault.class, () -> Query.parse(invalid, 25)).status);
        }
        var item = UUID.randomUUID();
        var q = Query.parse(Map.of("state", "MANUAL", "limit", "100"), 25);
        var cursor = q.cursor(Map.of("id", item));
        assertEquals(100, q.limit());
        assertEquals(item, Query.parse(Map.of("state", "MANUAL", "cursor", cursor), 25).before());
    }
}
