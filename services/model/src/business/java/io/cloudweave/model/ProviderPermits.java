package io.cloudweave.model;

import static io.cloudweave.model.ProviderPermitScripts.*;

import io.cloudweave.cluster.CacheKeys;
import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.common.Fault;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.springframework.stereotype.Component;

import redis.clients.jedis.*;
import redis.clients.jedis.exceptions.JedisException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Hard admission for a shared upstream quota. Every physical attempt obtains its own lease.
 * The project ledger remains the sole source of billing decisions.
 */
@Component
public final class ProviderPermits implements AutoCloseable {
    public record Limits(int concurrent, int rpm, int tpm, int leaseSeconds, int projectCap, int onlineReserve) {
        public Limits {
            if (concurrent < 1 || concurrent > 100_000 || rpm < 1 || rpm > 1_000_000
                    || tpm < 1 || tpm > 2_000_000_000 || leaseSeconds < 3 || leaseSeconds > 3600
                    || projectCap < 0 || projectCap > concurrent || onlineReserve < 0 || onlineReserve > concurrent)
                throw Fault.invalid("模型配额、租期或保留额度不合法");
        }
    }

    public interface Lease extends AutoCloseable {
        /** Last observed total input plus output tokens. Absence of a receipt retains the estimate. */
        void used(int tokens);
        /** Local fail-closed check before sending the request and forwarding each frame. */
        void check();
        @Override void close();
    }

    private static final Pattern SCOPE = Pattern.compile("[a-z0-9]{64}");
    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private final String namespace;
    private final MeterRegistry meters;
    private final JedisPooled client;
    private final ScheduledThreadPoolExecutor renewals;
    private final AtomicBoolean stopped = new AtomicBoolean();

    public ProviderPermits(ClusterRedis.Settings settings, MeterRegistry meters) {
        this.meters = meters;
        namespace = settings.namespace();
        renewals = new ScheduledThreadPoolExecutor(4, Thread.ofPlatform()
                .daemon(true).name("provider-lease-", 0).factory());
        renewals.setRemoveOnCancelPolicy(true);
        // Unlike optional vector caching this quota must work even when ingress limiting is off.
        if (namespace == null || !namespace.matches("[a-zA-Z0-9_-]{1,48}")
                || settings.host() == null || settings.host().isBlank()
                || settings.password() == null || settings.password().isBlank()) {
            client = null;
            return;
        }
        var pool = new GenericObjectPoolConfig<Connection>();
        pool.setMaxTotal(12);
        pool.setMaxWait(Duration.ofMillis(75));
        var options = DefaultJedisClientConfig.builder().timeoutMillis(350)
                .ssl(settings.tls()).password(settings.password());
        if (settings.username() != null && !settings.username().isBlank()) options.user(settings.username());
        var address = new HostAndPort(settings.host(), settings.port() == null ? 6379 : settings.port());
        client = new JedisPooled(address, options.build(), pool);
    }

    /** Configuration readiness. An actual grant always requires a successful atomic Redis write. */
    public boolean available() {
        return client != null && !stopped.get();
    }

    private String prefix(String group) {
        if (group == null || !GROUP.matcher(group).matches()) throw Fault.invalid("模型配额组标识不合法");
        return namespace + ":provider:{" + group + "}:";
    }

    private List<String> cooldownKey(String scope) {
        if (scope == null || !SCOPE.matcher(scope).matches()) throw Fault.invalid("模型冷却标识不合法");
        return List.of(namespace + ":provider:cooling:" + scope);
    }

    /** The caller hashes a typed group or credential identity. No plaintext credentials reach Redis. */
    public void cool(String scope, long millis) {
        cool(scope, millis, Cooldown.AUTH);
    }

    // Stable wire values. 1 was the undifferentiated marker in the previous script.
    enum Cooldown { READY, AUTH, THROTTLE, SERVER, TIMEOUT, CONNECTION }

    void cool(String scope, long millis, Cooldown reason) {
        if (millis <= 0 || millis > Integer.MAX_VALUE) throw Fault.invalid("模型冷却时间不合法");
        if (reason == Cooldown.READY) throw Fault.invalid("无效的冷却类型");
        run(COOL, cooldownKey(scope), List.of(Long.toString(millis), Integer.toString(reason.ordinal())));
    }

    public boolean cooling(String scope) {
        return reason(scope) != Cooldown.READY;
    }

    Cooldown reason(String scope) {
        long code = run(COOLING, cooldownKey(scope), List.of());
        if (code < 0 || code >= Cooldown.values().length) throw unavailable();
        return Cooldown.values()[(int) code];
    }

    /** Snapshot for ranking only. Two callers seeing the same value still have to acquire. */
    public int active(String group) {
        return (int) run(ACTIVE, List.of(prefix(group) + "live"), List.of());
    }

    public Lease acquire(String group, Limits limits, String project, boolean assessment, int estimatedTokens) {
        if (limits == null || project == null || project.isBlank() || estimatedTokens <= 0)
            throw Fault.invalid("模型调用需要项目、额度规则和正数 Token 预估");
        String base = prefix(group);
        // Membership is established from the authenticated project, never from the caller's prompt.
        var keys = new ArrayList<>(List.of(base + "live", base + "starts", base + "usage",
                base + "limits", base + "project:" + CacheKeys.key(project)));
        if (assessment) keys.add(base + "assessment");
        String id = UUID.randomUUID().toString();
        int ttlMs = limits.leaseSeconds() * 1000;
        var arguments = List.of(id, Integer.toString(ttlMs), Integer.toString(estimatedTokens),
                Integer.toString(limits.concurrent()), Integer.toString(limits.rpm()), Integer.toString(limits.tpm()),
                Integer.toString(limits.projectCap()), Integer.toString(limits.onlineReserve()));
        for (int batch = 0; batch < 8; batch++) {
            long start = System.nanoTime();
            int result = (int) run(ACQUIRE, keys, arguments);
            switch (result) {
                case -1 -> { continue; } // Limit work per Redis invocation after a long idle gap.
                case 0 -> {
                    var lease = new Permit(keys, id, ttlMs, start);
                    lease.start();
                    count("acquired");
                    return lease;
                }
                case 1 -> throw denied("PROVIDER_CONCURRENT_LIMIT");
                case 2 -> throw denied("PROVIDER_RPM_LIMIT");
                case 3 -> throw denied("PROVIDER_TPM_LIMIT");
                case 4 -> throw denied("PROVIDER_PROJECT_LIMIT");
                case 5 -> throw denied("PROVIDER_ONLINE_RESERVED");
                case 6 -> {
                    count("limits_mismatch");
                    throw new Fault(503, "PROVIDER_LIMITS_MISMATCH", "共享模型额度配置不一致，请检查实例配置");
                }
                default -> throw unavailable();
            }
        }
        count("prune_pending");
        throw unavailable();
    }

    private long run(Script script, List<String> keys, List<String> arguments) {
        if (!available()) throw unavailable();
        try {
            return script.eval(client, keys, arguments);
        } catch (JedisException | IllegalStateException failure) {
            count("unavailable");
            throw unavailable();
        }
    }

    private Fault denied(String code) {
        count(code);
        return new Fault(429, code, "共享模型额度已满，请稍后重试");
    }

    private static Fault unavailable() {
        return new Fault(503, "PROVIDER_QUOTA_UNAVAILABLE", "模型额度服务暂不可用");
    }

    private void count(String result) {
        meters.counter("cw.provider.permits", "result", result).increment();
    }

    @PreDestroy
    @Override public void close() {
        if (!stopped.compareAndSet(false, true)) return;
        renewals.shutdownNow();
        if (client != null) client.close();
    }

    private final class Permit implements Lease {
        private final List<String> keys;
        private final String id;
        private final int ttlMs;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile long deadline;
        private volatile boolean lost;
        private volatile int actual = -1;
        private ScheduledFuture<?> task;

        Permit(List<String> keys, String id, int ttlMs, long start) {
            this.keys = keys;
            this.id = id;
            this.ttlMs = ttlMs;
            deadline = start + TimeUnit.MILLISECONDS.toNanos(ttlMs);
        }

        void start() {
            try {
                check();
                task = renewals.scheduleWithFixedDelay(this::renew, ttlMs / 3, ttlMs / 3, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException | Fault ex) {
                close();
                throw unavailable();
            }
        }

        private void renew() {
            if (closed.get() || lost) return;
            long start = System.nanoTime();
            try {
                if (start - deadline < 0 && run(RENEW, keys, List.of(id, Integer.toString(ttlMs))) == 1) {
                    deadline = start + TimeUnit.MILLISECONDS.toNanos(ttlMs);
                    return;
                }
            } catch (Fault unavailable) {
                // A failed renewal cannot demonstrate continued ownership.
            }
            lost = true;
            if (!closed.get()) count("lost");
        }

        @Override public void check() {
            if (closed.get() || stopped.get() || lost || System.nanoTime() - deadline >= 0)
                throw new Fault(503, "PROVIDER_LEASE_LOST", "模型调用租约已失效");
        }

        @Override public void used(int tokens) {
            if (tokens < 0) throw Fault.invalid("实际 Token 数不能为负数");
            actual = tokens;
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            if (task != null) task.cancel(false);
            try {
                run(RELEASE, keys, List.of(id, Integer.toString(actual)));
                count("released");
            } catch (Fault unavailable) {
                // Keep the conservative estimate and let the lease expire. Never replay paid work.
                count("release_deferred");
            }
        }
    }
}
