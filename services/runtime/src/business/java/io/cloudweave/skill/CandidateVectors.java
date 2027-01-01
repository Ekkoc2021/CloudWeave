package io.cloudweave.skill;

import io.cloudweave.common.Fault;
import io.cloudweave.model.ModelProfile;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/**
 * Only immutable, authorized metadata enters this process-local cache. Never wait while holding a
 * monitor.
 */
final class CandidateVectors {
    record Namespace(String project, String ref, ModelProfile profile, UUID epoch) {
        Namespace(String project, String ref, ModelProfile profile) {
            this(project, ref, profile, null);
        }
    }

    private record Key(Namespace space, String text) {}

    private final com.github.benmanes.caffeine.cache.Cache<Key, float[]> ready =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .maximumSize(512).expireAfterWrite(java.time.Duration.ofMinutes(10)).build();
    private SharedVectors shared;

    void enable(SharedVectors shared) {
        this.shared = shared;
    }

    private final Map<Key, CompletableFuture<float[]>> pending = new HashMap<>();

    Map<String, float[]> get(
            Namespace space,
            List<String> texts,
            int batch,
            Function<List<String>, List<float[]>> load) {
        Map<String, float[]> result = new HashMap<>();
        Map<Key, CompletableFuture<float[]>> owned = new LinkedHashMap<>(),
                waiting = new LinkedHashMap<>();
        synchronized (this) {
            for (String text : new LinkedHashSet<>(texts)) {
                var key = new Key(space, text);
                float[] hit = ready.getIfPresent(key);
                if (hit != null) {
                    result.put(text, hit);
                    continue;
                }
                var f = pending.get(key);
                if (f == null) {
                    f = new CompletableFuture<>();
                    owned.put(key, f);
                    pending.put(key, f);
                }
                waiting.put(key, f);
            }
        }
        // Complete all keys we own before joining anyone else's batch.
        var keys = List.copyOf(owned.keySet());
        try {
            for (int i = 0; i < keys.size(); i += batch) {
                var part = keys.subList(i, Math.min(keys.size(), i + batch));
                var batchTexts = part.stream().map(Key::text).toList();
                var batchResult = shared == null ? new SharedVectors.Batch(load.apply(batchTexts), true)
                        : shared.resolve(space, batchTexts, load);
                var vectors = batchResult.values();
                if (vectors.size() != part.size())
                    throw new Fault(502, "EMBEDDING_REJECTED", "候选向量数量不符");
                for (var v : vectors) SemanticRouter.cosine(v, v);
                synchronized (this) {
                    for (int j = 0; j < part.size(); j++) {
                        var key = part.get(j);
                        if (batchResult.cacheable()) ready.put(key, vectors.get(j));
                        pending.remove(key).complete(vectors.get(j));
                    }
                }
            }
        } catch (RuntimeException | Error ex) {
            synchronized (this) {
                owned.forEach(
                        (k, f) -> {
                            if (pending.remove(k, f)) f.completeExceptionally(ex);
                        });
            }
            throw ex;
        }
        waiting.forEach((k, f) -> result.put(k.text(), join(f)));
        return result;
    }

    private float[] join(CompletableFuture<float[]> f) {
        try {
            return f.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Fault(504, "TIMEOUT", "等待候选向量已中断");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Fault fault) throw fault;
            throw new Fault(502, "EMBEDDING_REJECTED", "候选加载失败");
        } catch (TimeoutException e) {
            throw new Fault(503, "EMBEDDING_FAILED", "候选加载超时");
        }
    }
}
