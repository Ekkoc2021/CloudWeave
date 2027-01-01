package io.cloudweave.model;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.common.Fault;
import io.cloudweave.model.ProviderPermits.Limits;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import redis.clients.jedis.Jedis;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

class ProviderPermitsTest {
    private static final Limits ONE = new Limits(1, 8, 100, 3, 0, 0);
    private static final Limits TWO = new Limits(2, 8, 100, 3, 0, 0);

    private static ClusterRedis.Settings settings(int port, String password, String namespace) {
        return new ClusterRedis.Settings("127.0.0.1", port, null, password, false, namespace, false, 0, Map.of());
    }

    private static void denied(String code, Runnable attempt) {
        var fault = assertThrows(Fault.class, attempt::run);
        assertEquals(429, fault.status);
        assertEquals(code, fault.code);
    }

    @Test void invalidSettingsNeverBecomeUnlimited() {
        assertThrows(Fault.class, () -> new Limits(0, 1, 1, 3, 0, 0));
        assertThrows(Fault.class, () -> new Limits(1, 1, 1, 2, 0, 0));
        assertThrows(Fault.class, () -> new Limits(1, 1, 1, 3, 2, 0));
        assertThrows(Fault.class, () -> new Limits(1, 1, 1, 3, 0, 2));
        try (var service = new ProviderPermits(settings(1, null, "none"), new SimpleMeterRegistry())) {
            assertFalse(service.available());
            assertEquals(503, assertThrows(Fault.class, () -> service.acquire("ds", ONE, "p", false, 3)).status);
            assertEquals(503, assertThrows(Fault.class, () -> service.active("ds")).status);
            assertEquals(400, assertThrows(Fault.class, () -> service.active("x}:bad")).status);
            assertEquals(400, assertThrows(Fault.class, () -> service.acquire("ds", ONE, "p", false, 0)).status);
        }
    }

    @Test void failedConnectionCannotIssueAPermitOrExposeCredentials() {
        try (var service = new ProviderPermits(settings(1, "fake-credential", "none"), new SimpleMeterRegistry())) {
            var failure = assertThrows(Fault.class, () -> service.acquire("ds", ONE, "p", false, 1));
            assertEquals(503, failure.status);
            assertEquals("PROVIDER_QUOTA_UNAVAILABLE", failure.code);
            assertFalse(failure.toString().contains("fake-credential"));
        }
    }

    /** Explicitly opt in with a disposable local Redis. No KEYS, FLUSH or global changes. */
    @Nested
    @EnabledIfEnvironmentVariable(named = "CW_PROBE_REDIS_PORT", matches = "[0-9]+")
    class LocalRedis {
        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private final String namespace = "cwtest" + UUID.randomUUID();
        private final String prefix = namespace + ":provider:{ds}:";
        private ProviderPermits left, right;
        private Jedis redis;

        @BeforeEach void connect() {
            var config = settings(Integer.parseInt(System.getenv("CW_PROBE_REDIS_PORT")),
                    System.getenv("CW_REDIS_PASSWORD"), namespace);
            left = new ProviderPermits(config, meters);
            right = new ProviderPermits(config, meters);
            redis = new Jedis(config.host(), config.port());
            redis.auth(config.password());
            assertTrue(left.available());
            assertEquals(0, right.active("ds"));
        }

        @AfterEach void disconnect() {
            left.close();
            right.close();
            redis.close();
            meters.close();
        }

        @Test void cooldownExtendsWithoutShorteningAndExpiresAcrossInstances() throws Exception {
            String scope = "a".repeat(64);
            assertFalse(left.cooling(scope));
            left.cool(scope, 3000);
            right.cool(scope, 5);
            assertTrue(redis.pttl(namespace + ":provider:cooling:" + scope) > 100);
            right.cool(scope, 15000);
            assertTrue(redis.pttl(namespace + ":provider:cooling:" + scope) > 3000);
            assertTrue(left.cooling(scope));
            String shortScope = "b".repeat(64);
            assertFalse(right.cooling(shortScope));
            right.cool(shortScope, 50);
            Thread.sleep(120);
            assertFalse(left.cooling(shortScope));
            assertThrows(Fault.class, () -> left.cool("not-a-digest", 100));
            assertThrows(Fault.class, () -> left.cool(scope, 0));
            assertThrows(Fault.class, () -> left.cooling("not-a-digest"));
        }

        @Test void projectLimitCombinesOnlineAndAssessmentButLeavesOtherProjectsFree() {
            var limits = new Limits(4, 10, 100, 3, 2, 0);
            try (var call = left.acquire("ds", limits, "fiber", false, 10);
                 var evaluation = right.acquire("ds", limits, "fiber", true, 20)) {
                denied("PROVIDER_PROJECT_LIMIT", () -> left.acquire("ds", limits, "fiber", true, 1));
                denied("PROVIDER_PROJECT_LIMIT", () -> right.acquire("ds", limits, "fiber", false, 1));
                left.acquire("ds", limits, "billing", false, 40).close();
                assertEquals(2, right.active("ds"));
                assertEquals(3, redis.zcard(prefix + "starts"));
                assertEquals("70", redis.hget(prefix + "usage", "total"));
                call.check();
                evaluation.check();
            }
            left.acquire("ds", limits, "fiber", false, 5).close();
            assertEquals(0, right.active("ds"));
        }

        @Test void assessmentCapIsGroupWideAndOnlineCanUseAllFreeSeats() {
            var limits = new Limits(3, 10, 100, 3, 0, 2);
            try (var batch = left.acquire("ds", limits, "billing", true, 5);
                 var online = right.acquire("ds", limits, "fiber", false, 5)) {
                denied("PROVIDER_ONLINE_RESERVED", () -> right.acquire("ds", limits, "fiber", true, 1));
                try (var last = right.acquire("ds", limits, "fiber", false, 1)) {
                    denied("PROVIDER_CONCURRENT_LIMIT", () -> left.acquire("ds", limits, "other", false, 1));
                    batch.check();
                    online.check();
                    last.check();
                }
            }
            right.acquire("ds", limits, "fiber", true, 5).close();
            assertEquals(0, redis.zcard(prefix + "assessment"));
        }

        @Test void fullReservationRejectsOnlyAssessment() {
            var limits = new Limits(1, 10, 100, 3, 0, 1);
            denied("PROVIDER_ONLINE_RESERVED", () -> left.acquire("ds", limits, "fiber", true, 8));
            assertEquals(0, redis.zcard(prefix + "starts"));
            right.acquire("ds", limits, "fiber", false, 5).close();
        }

        @Test void projectAndAssessmentSeatsRenewAndExpireWithTheirOwner() throws Exception {
            var limits = new Limits(4, 10, 100, 3, 1, 2);
            var stopped = left.acquire("ds", limits, "a", true, 5);
            left.close();
            try (var healthy = right.acquire("ds", limits, "b", true, 5)) {
                Thread.sleep(3350);
                healthy.check();
                denied("PROVIDER_PROJECT_LIMIT", () -> right.acquire("ds", limits, "b", false, 1));
                try (var reclaimed = right.acquire("ds", limits, "a", true, 5)) {
                    reclaimed.check();
                    stopped.close();
                    denied("PROVIDER_ONLINE_RESERVED", () -> right.acquire("ds", limits, "c", true, 1));
                }
                assertEquals(1, redis.zcard(prefix + "assessment"));
            }
        }

        @Test void conflictingReplicaMustDrainLeasesAndWindowBeforeChangingPolicy() {
            var first = left.acquire("ds", ONE, "fiber", true, 5);
            var stale = assertThrows(Fault.class, () -> right.acquire("ds", TWO, "billing", false, 1));
            assertEquals(503, stale.status);
            assertEquals("PROVIDER_LIMITS_MISMATCH", stale.code);
            first.close();
            assertEquals("PROVIDER_LIMITS_MISMATCH",
                    assertThrows(Fault.class, () -> right.acquire("ds", TWO, "billing", false, 1)).code);
            String firstId = redis.zrange(prefix + "starts", 0, 0).getFirst();
            redis.zadd(prefix + "starts", 1, firstId);
            right.acquire("ds", TWO, "billing", false, 1).close();
            assertEquals("1", redis.hget(prefix + "usage", "total"));
        }

        @Test void twoModelInstancesRaceForOneSeat() throws Exception {
            var barrier = new CyclicBarrier(2);
            var winner = new ConcurrentLinkedQueue<ProviderPermits.Lease>();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var a = pool.submit(() -> compete(left, barrier, winner));
                var b = pool.submit(() -> compete(right, barrier, winner));
                assertEquals(1, a.get(5, TimeUnit.SECONDS) + b.get(5, TimeUnit.SECONDS));
                assertEquals(1, right.active("ds"));
                try (var spare = right.acquire("qwen", ONE, "project", false, 100)) {
                    spare.check();
                }
            } finally {
                winner.forEach(ProviderPermits.Lease::close);
            }
            assertEquals(0, left.active("ds"));
        }

        private int compete(ProviderPermits node, CyclicBarrier barrier,
                            ConcurrentLinkedQueue<ProviderPermits.Lease> winner) throws Exception {
            barrier.await(3, TimeUnit.SECONDS);
            try {
                winner.add(node.acquire("ds", ONE, "project", false, 40));
                return 1;
            } catch (Fault admittedElsewhere) {
                assertEquals("PROVIDER_CONCURRENT_LIMIT", admittedElsewhere.code);
                return 0;
            }
        }

        @Test void settleOnlyOnceAndKeepAttemptsWithoutReceipt() {
            var first = left.acquire("ds", TWO, "p", false, 90);
            denied("PROVIDER_TPM_LIMIT", () -> right.acquire("ds", TWO, "p", false, 11));
            first.used(25);
            first.close();
            first.close();
            assertEquals(503, assertThrows(Fault.class, first::check).status);
            right.acquire("ds", TWO, "p", false, 75).close();
            denied("PROVIDER_TPM_LIMIT", () -> left.acquire("ds", TWO, "p", false, 1));
            assertEquals("100", redis.hget(prefix + "usage", "total"));
            assertEquals(2, redis.zcard(prefix + "starts"));
        }

        @Test void excessTokensBlockNextAttemptAndExpiredStartsLeaveTheWindow() {
            try (var first = left.acquire("ds", ONE, "p", false, 10)) {
                first.used(110);
            }
            denied("PROVIDER_TPM_LIMIT", () -> right.acquire("ds", ONE, "p", false, 1));
            String firstId = redis.zrange(prefix + "starts", 0, 0).getFirst();
            redis.zadd(prefix + "starts", 1, firstId); // age only this test's attempt
            right.acquire("ds", ONE, "p", false, 5).close();
            assertEquals("5", redis.hget(prefix + "usage", "total"));
            assertEquals(1, redis.zcard(prefix + "starts"));
        }

        @Test void rpmLimitIncludesFailedAttemptsAndDoesNotMoveOnRenewal() {
            var config = new Limits(3, 1, 100, 3, 0, 0);
            left.acquire("ds", config, "a", true, 1).close();
            denied("PROVIDER_RPM_LIMIT", () -> right.acquire("ds", config, "b", false, 1));
            assertEquals(0, left.active("ds"));
        }

        @Test void liveStreamRenewsButStoppedNodeCannotHoldOrFreeAnotherOwnersSlot() throws Exception {
            var abandoned = left.acquire("ds", ONE, "p", false, 1);
            left.close(); // model process no longer sends renewals
            try (var healthy = right.acquire("stream", ONE, "p", false, 1)) {
                Thread.sleep(3350);
                healthy.check();
                assertEquals(1, right.active("stream"));
                assertEquals(0, right.active("ds"));
                try (var replacement = right.acquire("ds", ONE, "p", false, 1)) {
                    abandoned.close();
                    replacement.check();
                    assertEquals(1, right.active("ds"));
                }
            }
            assertEquals(1, meters.counter("cw.provider.permits", "result", "release_deferred").count());
        }

        @Test void lateRenewalAndReleaseCannotResurrectOrFreeAReplacement() throws Exception {
            var first = left.acquire("ds", ONE, "p", false, 5);
            String expiredId = redis.zrange(prefix + "live", 0, 0).getFirst();
            redis.zadd(prefix + "live", 1, expiredId);
            try (var second = right.acquire("ds", ONE, "p", false, 10)) {
                Thread.sleep(1400);
                assertEquals("PROVIDER_LEASE_LOST", assertThrows(Fault.class, first::check).code);
                first.used(8);
                first.close();
                second.check();
                assertEquals(1, right.active("ds"));
                assertEquals("18", redis.hget(prefix + "usage", "total"));
            }
        }
    }
}
