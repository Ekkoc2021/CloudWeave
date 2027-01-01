package io.cloudweave.skill;

import io.cloudweave.cluster.ClusterRedis;

import java.nio.ByteBuffer;
import io.cloudweave.cluster.CacheKeys;
import java.util.*;
import java.util.function.Function;

/** Only cache embeddings of authorized candidate descriptions. Questions never enter this layer. */
final class SharedVectors {
    private final ClusterRedis redis;

    SharedVectors(ClusterRedis redis) { this.redis = redis; }

    record Batch(List<float[]> values, boolean cacheable) {}

    Batch resolve(CandidateVectors.Namespace space, List<String> texts,
                          Function<List<String>, List<float[]>> load) {
        if (!redis.vectors()) return new Batch(load.apply(texts), true);
        List<String> hashes = texts.stream().map(t -> hash(space, t)).toList();
        List<String> cached = redis.readVectors(hashes);
        if (cached == null) return new Batch(load.apply(texts), false);
        var missing = new ArrayList<String>();
        var values = new HashMap<String, float[]>();
        for (int i = 0; i < cached.size(); i++) {
            float[] value = decode(cached.get(i));
            if (value == null) missing.add(texts.get(i));
            else {
                values.put(texts.get(i), value);
                redis.count("vectors", "hit");
            }
        }
        boolean cacheable = true;
        if (!missing.isEmpty()) {
            var fresh = load.apply(missing);
            if (fresh.size() != missing.size())
                throw new io.cloudweave.common.Fault(502, "EMBEDDING_REJECTED", "候选向量数量不符");
            var records = new LinkedHashMap<String,String>();
            for (int i = 0; i < missing.size(); i++) {
                float[] v = fresh.get(i);
                SemanticRouter.cosine(v, v);
                String text = missing.get(i);
                values.put(text, v);
                if (v.length <= 8192) {
                    var bytes = ByteBuffer.allocate(v.length * Float.BYTES);
                    bytes.asFloatBuffer().put(v);
                    records.put(hash(space, text), Base64.getEncoder().encodeToString(bytes.array()));
                }
            }
            var accepted = redis.saveVectors(records);
            cacheable = accepted != null && accepted.size() == missing.size();
            if (cacheable) {
                for (int i = 0; i < missing.size(); i++) {
                    var winner = decode(accepted.get(i));
                    var text = missing.get(i);
                    if (winner == null || winner.length != values.get(text).length) {
                        cacheable = false;
                        redis.count("vectors", "invalid");
                    } else values.put(text, winner);
                }
            }
        }
        return new Batch(texts.stream().map(values::get).toList(), cacheable);
    }

    private static float[] decode(String value) {
        if (value == null || value.length() > 43692) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(value);
            if (bytes.length == 0 || bytes.length % 4 != 0 || bytes.length > 32768) return null;
            float[] result = new float[bytes.length / 4];
            ByteBuffer.wrap(bytes).asFloatBuffer().get(result);
            SemanticRouter.cosine(result, result);
            return result;
        } catch (IllegalArgumentException | io.cloudweave.common.Fault invalid) {
            return null;
        }
    }

    private static String hash(CandidateVectors.Namespace space, String text) {
        return CacheKeys.key(space.project(), space.ref(), String.valueOf(space.profile()),
                String.valueOf(space.epoch()), text);
    }
}
