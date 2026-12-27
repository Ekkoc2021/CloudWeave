package io.cloudweave.context;

import io.cloudweave.common.Fault;
import io.cloudweave.context.SqlContext.Frame;
import io.cloudweave.governance.InferenceMeter;
import io.cloudweave.knowledge.TextIndex;
import io.cloudweave.model.*;
import io.cloudweave.resilience.Attempts;
import io.cloudweave.runtime.Execution;

import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

/** Search only already-authorized user questions. No independent vector copy survives erasure. */
@Service
record ArchiveRecall(
        ModelDirectory models,
        InferenceMeter meter,
        Attempts attempts,
        io.cloudweave.identity.Identities identities) {
    static final int VECTOR_WINDOW = 4;
    private static final Pattern FIELD = Pattern.compile("(?m)^\\s*(目标|进度|偏好|决策|下一步|资源)\\s*[:：]");

    record Result(String mode, String note, int tokens, List<Frame> frames) {
        static Result empty(String mode) {
            return new Result(mode, "", 0, List.of());
        }
    }

    static List<Frame> eligible(List<Frame> frames, int window) {
        return frames.stream()
                .skip(window)
                .filter(
                        f -> {
                            String q = f.turn().question();
                            return q.length() <= 1024
                                    && !FIELD.matcher(q).find()
                                    && MemoryGuard.eligible(q);
                        })
                .toList();
    }

    Result find(
            Execution e,
            MemoryProfile profile,
            List<Frame> frames,
            int window,
            ContextWindow.Selection current) {
        if (profile == null || profile.archive() == null) return Result.empty("OFF");
        var plan = profile.archive();
        int tokens = Math.min(plan.tokens(), profile.tokenBudget() - current.tokens());
        int chars = e.spec.limits().historyChars() - current.chars();
        var candidates = eligible(frames, window);
        String query = e.task.input().message();
        if (tokens < 16 || chars < 12 || candidates.isEmpty() || !MemoryGuard.eligible(query))
            return Result.empty("SKIPPED");
        var words = Set.copyOf(TextIndex.keywords(query));
        var scores = new HashMap<Frame, Double>();
        var lexical = new HashMap<Frame, Double>();
        for (Frame f : candidates) {
            var terms = TextIndex.keywords(f.turn().question());
            long common = terms.stream().filter(words::contains).count();
            if (common > 0)
                lexical.put(f, common / Math.sqrt((double) words.size() * terms.size()));
        }
        merge(scores, lexical, candidates);
        String mode = plan.mode().name();
        if (plan.mode() == MemoryProfile.Search.HYBRID) {
            var target = models.target(e.actor, plan.embeddingRef(), ModelProfile.Kind.EMBEDDING);
            var similarities = new HashMap<Frame, Double>();
            try {
                float[] vector = embed(e, target, query);
                for (var f : candidates.stream().limit(VECTOR_WINDOW).toList()) {
                    double similarity = cosine(vector, embed(e, target, f.turn().question()));
                    if (similarity >= plan.threshold()) similarities.put(f, similarity);
                }
                merge(scores, similarities, candidates);
            } catch (Fault error) {
                if (!plan.fallback() || !"EMBEDDING_FAILED".equals(error.code)) throw error;
                mode = "KEYWORD_FALLBACK";
            }
        }
        return pack(mode, ordered(scores, candidates), plan.topK(), tokens, chars);
    }

    private float[] embed(Execution e, ModelDirectory.Target target, String text) {
        identities.fresh(e.actor);
        attempts.checkActive(e);
        return meter.embed(e.actor, e.task.run().runId(), "MEMORY", target, text);
    }

    private static List<Frame> ordered(Map<Frame, Double> ranks, List<Frame> candidates) {
        return candidates.stream()
                .filter(ranks::containsKey)
                .sorted(Comparator.comparingDouble((Frame f) -> ranks.get(f)).reversed())
                .toList();
    }

    private static void merge(
            Map<Frame, Double> scores, Map<Frame, Double> ranks, List<Frame> candidates) {
        int n = 0;
        for (Frame f : ordered(ranks, candidates)) scores.merge(f, 1.0 / (60 + (++n)), Double::sum);
    }

    static double cosine(float[] a, float[] b) {
        if (a.length != b.length) throw Fault.invalid("向量维度不匹配");
        double dot = 0, x = 0, y = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            x += a[i] * a[i];
            y += b[i] * b[i];
        }
        return x == 0 || y == 0 ? 0 : dot / Math.sqrt(x * y);
    }

    static Result pack(String mode, List<Frame> ranked, int limit, int tokens, int chars) {
        String note = "";
        var used = new ArrayList<Frame>();
        for (var f : ranked) {
            String proposed = note + "【历史提问，可能已失效】" + f.turn().question() + "\n";
            if (proposed.length() > chars || ContextWindow.tokens(proposed) + 4 > tokens) continue;
            used.add(f);
            note = proposed;
            if (used.size() == limit) break;
        }
        return new Result(
                mode, note, note.isEmpty() ? 0 : ContextWindow.tokens(note) + 4, List.copyOf(used));
    }
}
