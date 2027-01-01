package io.cloudweave.evaluation;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;

import java.io.IOException;
import java.util.*;

/** Schema of a judge response. Runtime validates it; only Evaluation assigns metrics. */
public final class JudgeReply {
    private static final ObjectReader JSON =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(16)
                                                    .maxNumberLength(64)
                                                    .build())
                                    .build())
                    .reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    public static final List<String> AXES =
            List.of("instructionFollowing", "roleConsistency", "clarity", "answerRelevance");

    private JudgeReply() {}

    public record Score(int grade, String reason, Map<String, Integer> dimensions) {}

    /** V2 is an atomic response. A partial or malformed verdict must never count as a V1 grade. */
    public static Score parse(String raw, boolean rubric) {
        var obj = object(raw, 4096);
        var score = obj.path("score");
        var reason = obj.path("reason");
        if (obj.size() != (rubric ? 2 + AXES.size() : 2)
                || !score.isIntegralNumber()
                || !score.canConvertToInt()
                || score.intValue() < 1
                || score.intValue() > 5
                || !reason.isTextual()) {
            throw invalid();
        }
        String text = reason.textValue().strip();
        if (text.isEmpty()
                || text.length() > 240
                || text.codePoints().anyMatch(JudgeReply::unsafe)
                || text.codePoints().allMatch(Character::isSpaceChar)) throw invalid();
        Map<String, Integer> result = new LinkedHashMap<>();
        if (rubric)
            for (String key : AXES) {
                var n = obj.path(key);
                if (!n.isIntegralNumber()
                        || !n.canConvertToInt()
                        || n.intValue() < 1
                        || n.intValue() > 5) throw invalid();
                result.put(key, n.intValue());
            }
        return new Score(score.intValue(), text, Collections.unmodifiableMap(result));
    }

    private static boolean unsafe(int cp) {
        return Character.isISOControl(cp)
                || Character.getType(cp) == Character.FORMAT
                || Character.getType(cp) == Character.SURROGATE;
    }

    static JsonNode object(String raw, int limit) {
        if (raw == null || raw.length() > limit) throw invalid();
        try {
            JsonNode root = JSON.readTree(raw);
            if (root == null || !root.isObject()) throw invalid();
            return root;
        } catch (IOException e) {
            // Parser diagnostics may contain both the input and vendor-specific content.
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("裁判结果不符合评分协议");
    }
}
