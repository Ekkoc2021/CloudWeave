package io.cloudweave.catalog;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.cluster.CacheKeys;
import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class PublishedSpecsConcurrencyTest {
    private static final String BODY = "{\"name\":\"line-a\"}";
    private final PublishedSpecs.Stamp stamp = new PublishedSpecs.Stamp(
            "telco", UUID.randomUUID(), UUID.randomUUID(), CacheKeys.content(BODY));
    private final Json json = new Json(new ObjectMapper());
    private final ClusterRedis redis = mock(ClusterRedis.class);

    @Test
    void disablingJoiningAllowsTwoSimultaneousMissesToLoadTheSameBody() throws Exception {
        var cache = new PublishedSpecs(json, 0);
        var both = new CountDownLatch(2);
        Callable<AgentSpec> read = () -> cache.resolve(stamp, redis, () -> {
            both.countDown();
            await(both);
            return BODY;
        });
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(read);
            var second = threads.submit(read);
            assertEquals(first.get(8, TimeUnit.SECONDS), second.get(8, TimeUnit.SECONDS));
            verify(redis, times(2)).readRelease(stamp.key());
            verify(redis, times(2)).saveRelease(stamp.key(), BODY);
        }
    }

    @Test
    void coldReadersJoinWithoutBlockingAnotherGeneration() throws Exception {
        var cache = new PublishedSpecs(json, 2000);
        var reads = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var joined = new CountDownLatch(1);
        doAnswer(i -> { joined.countDown(); return null; }).when(redis).count("release", "joined");
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = threads.submit(() -> cache.resolve(stamp, redis, () -> {
                reads.incrementAndGet();
                entered.countDown();
                await(joined);
                return BODY;
            }));
            await(entered);
            var next = new PublishedSpecs.Stamp(stamp.project(), stamp.release(),
                    UUID.randomUUID(), stamp.digest());
            assertEquals("line-a", cache.resolve(next, redis, () -> BODY).name());
            var follower = cache.resolve(stamp, redis, () -> fail("duplicate SQL"));
            assertSame(owner.get(5, TimeUnit.SECONDS), follower);
            assertEquals(1, reads.get());
            verify(redis).readRelease(stamp.key());
            verify(redis).saveRelease(stamp.key(), BODY);
        }
    }

    @Test
    void timeoutChecksDigestAndNeverCancelsTheFirstLoader() throws Exception {
        var cache = new PublishedSpecs(json, 5);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = threads.submit(() -> cache.resolve(stamp, redis, () -> {
                entered.countDown();
                await(resume);
                return BODY;
            }));
            try {
                await(entered);
                assertThrows(Fault.class, () -> cache.resolve(stamp, redis, () -> "{}"));
                assertEquals("line-a", cache.resolve(stamp, redis, () -> BODY).name());
                verify(redis, times(2)).count("release", "wait_timeout");
                verify(redis, never()).saveRelease(any(), any());
            } finally {
                resume.countDown();
            }
            assertSame(owner.get(5, TimeUnit.SECONDS), cache.resolve(stamp, redis, () -> fail()));
        }
    }

    @Test
    void transactionBypassesWaitersAndDoesNotLeakDirtyValues() {
        var cache = new PublishedSpecs(json);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals("line-a", cache.resolve(stamp, redis, () -> BODY).name());
            verifyNoInteractions(redis);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertThrows(Fault.class, () -> cache.resolve(stamp, redis, () -> "{}"));
        assertEquals("line-a", cache.resolve(stamp, redis, () -> BODY).name());
        verify(redis, times(2)).readRelease(stamp.key());
    }

    @Test
    void oversizedLoadsStayOutOfBothCachesEvenWhenJoiningIsDisabled() {
        assertThrows(IllegalArgumentException.class, () -> new PublishedSpecs(json, -1));
        assertThrows(IllegalArgumentException.class, () -> new PublishedSpecs(json, 2001));
        var cache = new PublishedSpecs(json, 0);
        var large = BODY + " ".repeat(24576);
        var id = new PublishedSpecs.Stamp(stamp.project(), stamp.release(), stamp.epoch(),
                CacheKeys.content(large));
        for (int n = 0; n < 2; n++) assertEquals("line-a", cache.resolve(id, redis, () -> large).name());
        verify(redis, times(2)).readRelease(id.key());
        verify(redis, never()).saveRelease(any(), any());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CW_TEST_REDIS_HOST", matches = "127[.]0[.]0[.]1")
    void anotherStudioInstanceUsesTheRealSharedBodyButNeverAnotherGeneration() {
        var config = new ClusterRedis.Settings(System.getenv("CW_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("CW_TEST_REDIS_PORT")), null,
                System.getenv("CW_TEST_REDIS_PASSWORD"), false, "s127-" + UUID.randomUUID(),
                true, 0, Map.of());
        var metrics = new SimpleMeterRegistry();
        try (var one = new ClusterRedis(config, metrics); var two = new ClusterRedis(config, metrics)) {
            var a = new PublishedSpecs(json);
            var b = new PublishedSpecs(json);
            a.resolve(stamp, one, () -> BODY);
            assertEquals("line-a", b.resolve(stamp, two, () -> fail("L2 miss")).name());
            assertEquals(1, metrics.get("cw.redis.operations").tag("outcome", "hit").counter().count());
            var rollback = new PublishedSpecs.Stamp(stamp.project(), stamp.release(),
                    UUID.randomUUID(), stamp.digest());
            assertThrows(Fault.class, () -> b.resolve(rollback, two, () -> "{}"));
        }
    }

    private static void await(CountDownLatch signal) {
        try {
            assertTrue(signal.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            fail(failure);
        }
    }
}
