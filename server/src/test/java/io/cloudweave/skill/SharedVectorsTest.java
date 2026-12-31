package io.cloudweave.skill;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.common.Fault;
import io.cloudweave.model.ModelProfile;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class SharedVectorsTest {
    private static final ModelProfile MODEL = new ModelProfile(
            "emb", ModelProfile.Kind.EMBEDDING, "demo", "e", null, null, false, false);

    @Test void unreachableRedisFallsBackToOriginalLoaderAndDatabaseAdmission() {
        var registry = new SimpleMeterRegistry();
        try (var redis = new ClusterRedis(new ClusterRedis.Settings("127.0.0.1", 1, null, "fixture",
                false, "isolated", true, 1, Map.of()), registry)) {
            redis.enter("a");
            assertEquals(1, registry.get("cw.redis.operations").tag("outcome", "fallback").counter().count());
            var result = new SharedVectors(redis).resolve(space("a"), List.of("candidate"),
                    x -> List.of(new float[]{1,2}));
            assertFalse(result.cacheable());
            assertArrayEquals(new float[]{1,2}, result.values().getFirst());
        }
    }

    @Test @EnabledIfEnvironmentVariable(named="CW_TEST_REDIS_HOST", matches=".+")
    void differentNodesShareCandidateVectorsAndRateButNotOtherProjects() throws Exception {
        var settings = new ClusterRedis.Settings(System.getenv("CW_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("CW_TEST_REDIS_PORT")), null, System.getenv("CW_TEST_REDIS_PASSWORD"),
                false, "test-"+UUID.randomUUID(), true, 1, Map.of());
        try (var a = new ClusterRedis(settings, new SimpleMeterRegistry());
             var b = new ClusterRedis(settings, new SimpleMeterRegistry())) {
            var calls = new AtomicInteger();
            for (var node : List.of(a,b)) {
                var cache = new CandidateVectors();
                cache.enable(new SharedVectors(node));
                for (String project : List.of("line-a", "line-a", "line-b")) {
                    var result = cache.get(space(project), List.of("tool"), 8, keys -> {
                        calls.incrementAndGet();
                        return List.of(new float[]{project.equals("line-a") ? 1 : 2, 0});
                    });
                    assertEquals(project.equals("line-a") ? 1 : 2, result.get("tool")[0]);
                }
            }
            assertEquals(2, calls.get());
            a.enter("line-a");
            assertEquals("INGRESS_LIMIT", assertThrows(Fault.class, () -> b.enter("line-a")).code);
            b.enter("line-b");
            Thread.sleep(1050);
            b.enter("line-a");
        }
    }

    private CandidateVectors.Namespace space(String project) {
        return new CandidateVectors.Namespace(project, "emb@1", MODEL);
    }
}
