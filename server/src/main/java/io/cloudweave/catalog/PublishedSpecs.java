package io.cloudweave.catalog;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.cloudweave.cluster.CacheKeys;
import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Only the immutable body is cached. The authoritative query must resolve access, active/pinned
 * release, generation and fingerprint first. No shared mutable "current" pointer exists.
 */
final class PublishedSpecs {
    record Stamp(String project, UUID release, UUID epoch, String digest) {
        String key() {
            return CacheKeys.key(project, release.toString(), String.valueOf(epoch), digest);
        }
    }

    private static final int MAX_CHARS = 24576;
    private final Cache<Stamp, AgentSpec> local = Caffeine.newBuilder().maximumSize(256)
            .expireAfterWrite(Duration.ofMinutes(5)).build();
    private final Json json;

    PublishedSpecs(Json json) { this.json = json; }

    AgentSpec resolve(Stamp stamp, ClusterRedis redis, Supplier<String> source) {
        var hit = local.getIfPresent(stamp);
        if (hit != null) {
            redis.count("release", "local");
            return hit;
        }
        // Never contact Redis while holding admission/billing locks. Do not export a
        // just-created release when its publication transaction could still roll back.
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive()) {
            var body = checked(stamp, source.get());
            return json.read(body, AgentSpec.class);
        }
        var key = stamp.key();
        var body = redis.readRelease(key);
        if (body != null && body.length() <= MAX_CHARS && CacheKeys.content(body).equals(stamp.digest())) {
            redis.count("release", "hit");
            return remember(stamp, body);
        }
        if (body != null) redis.count("release", "invalid");
        body = checked(stamp, source.get());
        var spec = remember(stamp, body);
        if (body.length() <= MAX_CHARS) redis.saveRelease(key, body);
        return spec;
    }

    // A joined run snapshot already contains the body. No Redis/network call on this path.
    AgentSpec decode(UUID release, String body) {
        Stamp stamp = new Stamp("", release, null, CacheKeys.content(body));
        var hit = local.getIfPresent(stamp);
        return hit != null ? hit : remember(stamp, body);
    }

    private String checked(Stamp stamp, String body) {
        if (body == null || !CacheKeys.content(body).equals(stamp.digest()))
            throw Fault.conflict("发布内容发生变化，请按原幂等键重试");
        return body;
    }

    private AgentSpec remember(Stamp stamp, String body) {
        var spec = json.read(body, AgentSpec.class);
        if (body.length() <= MAX_CHARS) local.put(stamp, spec);
        return spec;
    }
}
