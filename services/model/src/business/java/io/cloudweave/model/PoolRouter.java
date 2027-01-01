package io.cloudweave.model;

import io.cloudweave.cluster.CacheKeys;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.model.PoolProperties.Group;
import io.cloudweave.model.PoolRevision.Entry;
import io.cloudweave.model.ProviderPermits.Cooldown;
import io.cloudweave.model.PoolRevision.Strategy;
import io.cloudweave.resilience.ResiliencePolicy.Failure;
import org.springframework.stereotype.Service;
import org.springframework.util.ConcurrentLruCache;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;

/** Select capacity for one physical attempt. ChatGateway alone owns the retry and replay policy. */
@Service
final class PoolRouter {
    private final PoolCatalog catalog;
    private final PoolTelemetry telemetry;
    private final ProviderPermits permits;
    private final ConcurrentLruCache<Binding, ModelPort> clients;

    PoolRouter(PoolCatalog catalog, ProviderPermits permits, ModelClientFactory factory, PoolTelemetry telemetry) {
        this.telemetry = telemetry;
        this.catalog = catalog;
        this.permits = permits;
        clients = new ConcurrentLruCache<>(128, binding -> {
            var b = binding.backend();
            String secret = catalog.open(binding.project(), binding.candidate().group(), binding.candidate().entry());
            return factory.create(binding.profile(), new ProviderSettings.Backend(
                    binding.project(), b.alias(), b.kind(), b.url(), secret, b.allowedModels()));
        });
    }

    boolean manages(String project, String alias) {
        return catalog.manages(project, alias);
    }

    private record Binding(String project, ModelProfile profile, ProviderSettings.Backend backend, Candidate candidate) {}
    private record Candidate(Group group, Entry entry) {
        String account() { return CacheKeys.key("account", group.id()); }
        String credential() { return CacheKeys.key("credential", entry.sealed()); }
    }

    record Request(Actor actor, ModelProfile profile, ProviderSettings.Backend backend) {}
    private record Ranked(Candidate candidate, double load, double tie) {}

    private List<Ranked> ranked(Request request) {
        var active = catalog.current(request.actor());
        if (active == null) throw empty();
        var pool = active.config();
        var groups = catalog.groups(request.actor().project(), request.profile().provider());
        var ranked = new ArrayList<Ranked>();
        for (var group : groups) {
            double load = groups.size() > 1 && pool.strategy() == Strategy.LEAST_BUSY
                    ? (double) permits.active(group.id()) / group.concurrent() : 0;
            for (var entry : pool.entries()) {
                if (!entry.enabled() || !entry.group().equals(group.id())) continue;
                // Exponential races implement weighted sampling without replacement.
                double tie = pool.strategy() == Strategy.PRIORITY ? -entry.weight()
                        : -Math.log1p(-ThreadLocalRandom.current().nextDouble()) / entry.weight();
                ranked.add(new Ranked(new Candidate(group, entry), load, tie));
            }
        }
        if (ranked.isEmpty()) throw empty();
        ranked.sort(Comparator.comparingDouble(Ranked::load).thenComparingDouble(Ranked::tie));
        return ranked;
    }

    private static Fault empty() {
        return new Fault(503, "MODEL_POOL_EMPTY", "未配置可用模型凭证，请联系项目所有者");
    }

    interface Invocation<T> {
        T run(ModelPort client, ProviderPermits.Lease lease, PoolTelemetry.Attempt attempt);
    }

    <T> T invoke(Request request, int estimate, boolean assessment, BiConsumer<Integer,Integer> usage,
                 Invocation<T> operation) {
        var attempt = telemetry.begin(request.profile().kind(), assessment);
        try {
            return send(request, estimate, assessment, usage, operation, attempt);
        } catch (RuntimeException failure) {
            if (!attempt.dispatched()) MeasuredCall.notSent(usage);
            attempt.failed(failure);
            throw failure;
        } finally {
            attempt.finish();
        }
    }

    private <T> T send(Request request, int estimate, boolean assessment, BiConsumer<Integer,Integer> usage,
                       Invocation<T> operation, PoolTelemetry.Attempt attempt) {
        String project = request.actor().project();
        var full = new HashSet<String>();
        Fault exhausted = null;
        Failure cooling = null;
        for (var rank : ranked(request)) {
            var candidate = rank.candidate();
            var g = candidate.group();
            if (full.contains(g.id())) continue;
            var reason = permits.reason(candidate.account());
            if (reason != Cooldown.READY) {
                if (cooling == null) cooling = switch (reason) {
                    case THROTTLE -> Failure.RATE_LIMIT;
                    case SERVER -> Failure.SERVER;
                    case CONNECTION -> Failure.CONNECTION;
                    case TIMEOUT -> Failure.TIMEOUT;
                    default -> null;
                };
                full.add(g.id());
                continue;
            }
            if (permits.cooling(candidate.credential())) continue;
            var limits = new ProviderPermits.Limits(g.concurrent(), g.rpm(), g.tpm(), g.leaseSeconds(),
                    g.projectCap(), g.onlineReserve());
            ProviderPermits.Lease lease;
            try {
                lease = permits.acquire(g.id(), limits, project, assessment, estimate);
            } catch (Fault rejected) {
                if (rejected.status != 429) throw rejected;
                full.add(g.id());
                exhausted = rejected;
                continue;
            }
            try (lease) {
                var client = clients.get(new Binding(project, request.profile(), request.backend(), candidate))
                        .observed((in, out) -> {
                            if (in != null && out != null && in > 0 && out >= 0 && (long) in + out < 100_000_000)
                                lease.used(in + out);
                            usage.accept(in, out);
                        });
                lease.check();
                attempt.dispatch();
                T result = operation.run(client, lease, attempt);
                lease.check();
                return result;
            } catch (RuntimeException failure) {
                // Never try a second provider here. Partial output, prior tool effects and usage belong
                // to this attempt even if the health write fails.
                markFailure(candidate, failure);
                throw failure;
            }
        }
        if (exhausted != null) throw exhausted;
        var fault = new Fault(503, "MODEL_POOL_COOLING", "所有模型凭证处于冷却期");
        if (cooling == null) throw fault;
        throw new ProviderErrors.Remote(new ProviderErrors.Problem(cooling, 0, fault));
    }

    private void markFailure(Candidate candidate, RuntimeException failure) {
        var error = failure.getCause() instanceof ProviderErrors.Remote sanitized
                ? sanitized.problem : ProviderErrors.classify(failure);
        try {
            if ("MODEL_AUTH".equals(error.fault().code)) {
                permits.cool(candidate.credential(), 300_000);
            } else if (error.reason() == Failure.RATE_LIMIT) {
                permits.cool(candidate.account(), Math.clamp(error.delayMs(), 1000L, 2_147_483_647L), Cooldown.THROTTLE);
            } else if (error.reason() == Failure.SERVER || error.reason() == Failure.CONNECTION ||
                    error.reason() == Failure.TIMEOUT) {
                permits.cool(candidate.account(), Math.clamp(error.delayMs(), 2000L, 2_147_483_647L),
                        Cooldown.valueOf(error.reason().name()));
            }
        } catch (Fault unavailable) {
            failure.addSuppressed(unavailable);
        }
    }
}
