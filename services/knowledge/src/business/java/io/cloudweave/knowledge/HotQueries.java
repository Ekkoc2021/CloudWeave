package io.cloudweave.knowledge;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile;
import io.cloudweave.knowledge.KnowledgePort.Source;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Two authorized successes to retain a result. A cold reader can wait for an identical
 * in-flight search, but must revalidate its own scope before counting as a second success.
 */
@Component
final class HotQueries {
    record Key(
            String project,
            String client,
            String user,
            MemberProfile.Channel channel,
            boolean fullLibrary,
            Set<String> documents,
            List<Knowledge.Index> indexes,
            String base,
            String profile,
            RetrievalProfile plan,
            int limit,
            String query) {
        static Key of(Actor actor, List<Knowledge.Index> indexes, String base, String ref,
                      RetrievalProfile plan, int limit, String query) {
            return new Key(actor.project(), actor.client(), actor.user(), actor.channel(),
                    actor.fullLibrary(), actor.fullLibrary() ? Set.of() : actor.rights().documents(),
                    List.copyOf(indexes), base, ref, plan, limit, query);
        }

        @Override public String toString() { return "Retrieval key [redacted]"; }
    }

    private record Slot(List<Source> sources) {}
    private final Cache<Key, Slot> slots;
    private final ConcurrentMap<Key, CompletableFuture<List<Source>>> loading = new ConcurrentHashMap<>();
    private final MeterRegistry meters;
    private final int waitMs;

    @Autowired
    HotQueries(MeterRegistry meters, @Value("${cw.retrieval-cache.wait-ms:500}") int waitMs) {
        this(meters, waitMs, Ticker.systemTicker());
    }

    HotQueries(MeterRegistry meters, int waitMs, Ticker ticker) {
        if (waitMs < 0 || waitMs > 5000)
            throw new IllegalArgumentException("Require 0 <= cw.retrieval-cache.wait-ms <= 5000");
        this.meters = meters;
        this.waitMs = waitMs;
        this.slots = Caffeine.newBuilder().ticker(ticker).maximumSize(256)
                .expireAfter(Expiry.writing((Key k, Slot s) -> Duration.ofSeconds(k.plan().hotSeconds())))
                .build();
    }

    final class Lookup implements AutoCloseable {
        private final Key key;
        private final List<Source> items;
        private final CompletableFuture<List<Source>> owner;
        private final boolean record;

        private Lookup(Key key, List<Source> items, CompletableFuture<List<Source>> owner, boolean record) {
            this.key = key;
            this.items = items;
            this.owner = owner;
            this.record = record;
        }

        List<Source> items() { return items; }

        void success(List<Source> sources) {
            if (!record || sources.isEmpty()) return;
            var safe = List.copyOf(sources);
            slots.asMap().compute(key, (k, previous) -> new Slot(previous == null ? null : safe));
            if (owner != null) owner.complete(safe);
        }

        @Override public void close() {
            if (owner != null) {
                // On failure, no evidence or a degraded answer, each waiter takes its own route.
                owner.complete(null);
                loading.remove(key, owner);
            }
        }
    }

    Lookup begin(Key key) {
        if (key.plan().hotSeconds() == 0 || TransactionSynchronizationManager.isActualTransactionActive())
            return new Lookup(key, null, null, false);
        var hit = ready(key);
        if (hit != null) return hit;
        if (waitMs == 0) return new Lookup(key, null, null, true);

        var mine = new CompletableFuture<List<Source>>();
        var leader = loading.putIfAbsent(key, mine);
        if (leader != null) return follow(key, leader);
        // Close the interval between the first probe and registering as the next owner.
        hit = ready(key);
        if (hit != null) {
            mine.complete(hit.items());
            loading.remove(key, mine);
            return hit;
        }
        return new Lookup(key, null, mine, true);
    }

    private Lookup ready(Key key) {
        var slot = slots.getIfPresent(key);
        if (slot == null || slot.sources() == null) return null;
        count("hit");
        return new Lookup(key, slot.sources(), null, false);
    }

    private Lookup follow(Key key, CompletableFuture<List<Source>> leader) {
        count("wait");
        try {
            var result = leader.get(waitMs, TimeUnit.MILLISECONDS);
            count(result == null ? "retry" : "joined");
            return new Lookup(key, result, null, true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Fault(503, "RETRIEVAL_INTERRUPTED", "等待检索时被中断");
        } catch (TimeoutException | ExecutionException ex) {
            count("timeout");
            return new Lookup(key, null, null, true);
        }
    }

    private void count(String outcome) {
        meters.counter("cw.knowledge.hot", "outcome", outcome).increment();
    }

    void evict(String project, String kb) {
        slots.asMap().keySet()
                .removeIf(
                        key ->
                                key.project().equals(project)
                                        && key.indexes().stream().anyMatch(i -> i.kb().equals(kb)));
    }
}
