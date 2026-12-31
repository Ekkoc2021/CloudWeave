package io.cloudweave.cluster;

import io.cloudweave.common.Fault;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import redis.clients.jedis.*;
import redis.clients.jedis.exceptions.JedisException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/** Shared accelerator. The ledger, permissions and hard admission caps stay in PostgreSQL. */
@Component
public final class ClusterRedis implements AutoCloseable {
    @ConfigurationProperties("cw.redis")
    public record Settings(String host, Integer port, String username, String password, boolean tls,
                           String namespace, boolean vectors, int ingressQps, Map<String,Integer> projects) {
        public Settings {
            projects = projects == null ? Map.of() : Map.copyOf(projects);
            if (ingressQps < 0 || ingressQps > 100000 || projects.values().stream().anyMatch(n -> n < 1 || n > 100000))
                throw new IllegalArgumentException("Invalid cw.redis ingress limit");
            if (vectors || ingressQps > 0 || !projects.isEmpty()) {
                if (namespace == null || !namespace.matches("[a-zA-Z0-9_-]{1,48}")
                        || host == null || host.isBlank() || password == null || password.isBlank())
                    throw new IllegalArgumentException("Configure cw.redis host, password and namespace");
            }
        }
        @Override public String toString() { return "Redis settings [redacted]"; }
    }

    private final Settings settings;
    private final JedisPooled client;
    private final MeterRegistry meters;

    public ClusterRedis(Settings settings, MeterRegistry meters) {
        this.settings = settings;
        this.meters = meters;
        if (!settings.vectors && settings.ingressQps == 0 && settings.projects.isEmpty()) {
            client = null;
            return;
        }
        var pool = new GenericObjectPoolConfig<Connection>();
        pool.setMaxTotal(12);
        pool.setMaxWait(Duration.ofMillis(40));
        client = new JedisPooled(address(), options(), pool);
    }

    private HostAndPort address() {
        return new HostAndPort(settings.host, settings.port == null ? 6379 : settings.port);
    }

    private JedisClientConfig options() {
        var options = DefaultJedisClientConfig.builder().timeoutMillis(150).ssl(settings.tls)
                .password(settings.password);
        if (settings.username != null && !settings.username.isBlank()) options.user(settings.username);
        return options.build();
    }

    public String reasoningTopic() {
        if (settings.host == null || settings.host.isBlank()
                || settings.password == null || settings.password.isBlank()
                || settings.namespace == null || !settings.namespace.matches("[a-zA-Z0-9_-]{1,48}"))
            throw new IllegalArgumentException("Reasoning relay requires Redis host, password and namespace");
        return settings.namespace + ":reasoning:v1";
    }

    // Dedicated blocking connections never occupy the ingress/cache pool.
    public Jedis openRelayConnection() {
        return new Jedis(address(), options());
    }

    // Count HTTP attempts, including retries; never use a caller-supplied key to evade the cap.
    private static final String LIMIT = """
            local t = redis.call('TIME')
            local now = t[1]*1000000 + t[2]
            redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now-1000000)
            if redis.call('ZCARD',KEYS[1]) >= tonumber(ARGV[1]) then return 0 end
            redis.call('ZADD',KEYS[1],now,ARGV[2])
            redis.call('PEXPIRE',KEYS[1],2000)
            return 1
            """;

    public void enter(String project) {
        int cap = settings.projects.getOrDefault(project, settings.ingressQps);
        if (cap == 0) return;
        Object allowed = attempt("ingress", c -> c.eval(LIMIT, List.of(settings.namespace + ":ingress:" + project),
                List.of(Integer.toString(cap), UUID.randomUUID().toString())));
        if (Long.valueOf(0).equals(allowed)) {
            count("ingress", "reject");
            throw new Fault(429, "INGRESS_LIMIT", "项目入口繁忙，请稍后重试");
        }
    }

    public String readRelease(String hash) {
        if (client == null) return null;
        return attempt("release", c -> c.get(settings.namespace + ":release:v1:" + hash));
    }

    public void saveRelease(String hash, String body) {
        if (client != null)
            attempt("release", c -> c.setex(settings.namespace + ":release:v1:" + hash, 900, body));
    }

    public boolean vectors() { return settings.vectors; }

    public List<String> readVectors(List<String> hashes) {
        if (hashes.isEmpty()) return List.of();
        var keys = hashes.stream().map(this::key).toArray(String[]::new);
        return attempt("vectors", c -> c.mget(keys));
    }

    // NX is the tie breaker if two workers miss L2 together. Return the accepted values in key order.
    public List<String> saveVectors(Map<String,String> records) {
        if (records.isEmpty()) return List.of();
        return attempt("vectors", c -> {
            try (var pipeline = c.pipelined()) {
                var winners = new java.util.ArrayList<Response<String>>();
                records.forEach((hash, value) -> {
                    pipeline.set(key(hash), value, redis.clients.jedis.params.SetParams.setParams().nx().ex(900));
                    winners.add(pipeline.get(key(hash)));
                });
                pipeline.sync();
                return winners.stream().map(Response::get).toList();
            }
        });
    }

    private String key(String hash) { return settings.namespace + ":candidates:v2:" + hash; }

    private <T> T attempt(String feature, Function<JedisPooled,T> operation) {
        try {
            T result = operation.apply(client);
            count(feature, "ok");
            return result;
        } catch (JedisException unavailable) {
            count(feature, "fallback");
            return null;
        }
    }

    public void count(String feature, String outcome) {
        meters.counter("cw.redis.operations", "feature", feature, "outcome", outcome).increment();
    }

    @PreDestroy
    @Override public void close() { if (client != null) client.close(); }
}
