package io.cloudweave.catalog;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.cluster.CacheKeys;
import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.common.Json;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

class ReleaseCacheTest {
    private static final String OLD = "{\"name\":\"old\"}";
    private static final String CURRENT = "{\"name\":\"current\"}";

    @Test
    void lateFillFromAnotherNodeCannotOverwriteANewPublicationOrRollback() {
        var shared = new ConcurrentHashMap<String, String>();
        var redis = mock(ClusterRedis.class);
        when(redis.readRelease(anyString())).thenAnswer(i -> shared.get(i.getArgument(0, String.class)));
        doAnswer(i -> shared.put(i.getArgument(0, String.class), i.getArgument(1, String.class)))
                .when(redis).saveRelease(anyString(), anyString());
        var nodeA = new PublishedSpecs(new Json(new ObjectMapper()));
        var nodeB = new PublishedSpecs(new Json(new ObjectMapper()));
        var old = stamp("line-a", UUID.randomUUID(), OLD);
        var current = stamp("line-a", UUID.randomUUID(), CURRENT);
        var rollback = stamp("line-a", old.release(), OLD);
        nodeA.resolve(old, redis, () -> {
            nodeB.resolve(current, redis, () -> CURRENT);
            return OLD;
        });
        assertEquals("current", nodeA.resolve(current, redis, () -> fail("expected L2 hit")).name());
        assertEquals("old", nodeB.resolve(rollback, redis, () -> OLD).name());
        assertNotEquals(old.key(), rollback.key());
        assertNotEquals(old.key(), new PublishedSpecs.Stamp(
                "line-b", old.release(), old.epoch(), old.digest()).key());
    }

    @Test
    void rejectMismatchedL2AndNeverCacheAMismatchedSource() {
        var redis = mock(ClusterRedis.class);
        var cache = new PublishedSpecs(new Json(new ObjectMapper()));
        var current = stamp("line-a", UUID.randomUUID(), CURRENT);
        when(redis.readRelease(current.key())).thenReturn(OLD);
        assertThrows(io.cloudweave.common.Fault.class, () -> cache.resolve(current, redis, () -> OLD));
        assertEquals("current", cache.resolve(current, redis, () -> CURRENT).name());
        verify(redis).saveRelease(current.key(), CURRENT);
    }

    private static PublishedSpecs.Stamp stamp(String project, UUID id, String body) {
        return new PublishedSpecs.Stamp(project, id, UUID.randomUUID(), CacheKeys.content(body));
    }
}
