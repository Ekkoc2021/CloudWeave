package io.cloudweave.evaluation;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.SemanticProbe.*;

import java.util.*;
import java.util.regex.Pattern;

/** Verifies extraction and provenance. Entailment remains a fallible judgment by the model. */
final class SemanticEvidence {
    private SemanticEvidence() {}

    private enum Verdict {
        SUPPORTED,
        CONTRADICTED,
        INSUFFICIENT
    }

    private enum Source {
        NOISE_ONLY,
        RELEVANT_ONLY,
        MIXED,
        NONE
    }

    private record Anchor(int index, int start, int end) {}

    private record Claim(
            int number,
            int start,
            int end,
            Verdict verdict,
            List<Anchor> citations,
            Verdict gold,
            Anchor goldSpan,
            Source supportSource) {}

    private record Summary(
            List<Integer> relevance,
            int answerRelevance,
            List<Claim> claims,
            int supported,
            int contradicted,
            int insufficient,
            int goldConflicts,
            int fromNoise,
            boolean hasReference) {}

    static Assessment check(Data data, Input policy, JsonNode reply) {
        fields(reply, "relevance", "answerRelevance", "claims");
        var relevance = reply.get("relevance");
        var rows = reply.get("claims");
        if (!relevance.isArray() || relevance.size() != data.contexts().size())
            throw invalid("相关度数量与片段不符");
        if (!rows.isArray() || rows.isEmpty() || rows.size() > 16) throw invalid("需要 1 至 16 条原子断言");
        var scores = new ArrayList<Integer>();
        for (var score : relevance) scores.add(integer(score, 5));
        int answer = integer(reply.get("answerRelevance"), 5);
        var claims = new ArrayList<Claim>();
        var cursor = new AnswerCursor(data.answer());
        for (var row : rows) {
            fields(row, "text", "verdict", "evidence", "gold", "goldQuote");
            String text = string(row.get("text"), 2400);
            int start = cursor.match(text);
            var verdict = verdict(row.get("verdict"));
            var citations = evidence(row.get("evidence"), verdict, data.contexts());
            var gold = verdict(row.get("gold"));
            var goldSpan = reference(row.get("goldQuote"), gold, data.reference());
            var source =
                    verdict == Verdict.SUPPORTED
                            ? source(citations, scores, policy.noiseBelow())
                            : Source.NONE;
            claims.add(
                    new Claim(
                            claims.size() + 1,
                            start,
                            start + text.length(),
                            verdict,
                            citations,
                            gold,
                            goldSpan,
                            source));
        }
        cursor.finish();
        return report(policy, scores, answer, List.copyOf(claims), data.reference() != null);
    }

    private static List<Anchor> evidence(JsonNode array, Verdict verdict, List<String> contexts) {
        if (!array.isArray()
                || array.size() > contexts.size()
                || array.isEmpty() != (verdict == Verdict.INSUFFICIENT))
            throw invalid("引用数量与断言结论不符");
        var indices = new HashSet<Integer>();
        var anchors = new ArrayList<Anchor>();
        for (var row : array) {
            fields(row, "index", "quote");
            int index = integer(row.get("index"), contexts.size());
            if (!indices.add(index)) throw invalid("同一断言中片段序号重复");
            anchors.add(anchor(index, contexts.get(index - 1), string(row.get("quote"), 500)));
        }
        return List.copyOf(anchors);
    }

    private static Anchor reference(JsonNode value, Verdict verdict, String reference) {
        String quote = string(value, 500);
        if (verdict == Verdict.INSUFFICIENT) {
            if (!quote.isEmpty()) throw invalid("参考结论缺证时不能给出引文");
            return null;
        }
        if (reference == null) throw invalid("缺少独立参考，不能提供参考判定");
        return anchor(0, reference, quote);
    }

    private static Anchor anchor(int index, String source, String quote) {
        int start = source.indexOf(quote);
        if (start < 0 || !meaningful(quote)) throw invalid("引文未逐字命中指定原文");
        return new Anchor(index, start, start + quote.length());
    }

    private static Source source(List<Anchor> citations, List<Integer> scores, int boundary) {
        int noise = 0;
        for (var citation : citations) if (scores.get(citation.index() - 1) < boundary) noise++;
        if (noise == 0) return Source.RELEVANT_ONLY;
        return noise == citations.size() ? Source.NOISE_ONLY : Source.MIXED;
    }

    private static Assessment report(
            Input policy, List<Integer> scores, int answer, List<Claim> claims, boolean reference) {
        int supported = 0,
                contradicted = 0,
                measured = 0,
                conflicts = 0,
                exposed = 0,
                noiseErrors = 0;
        for (var c : claims) {
            if (c.verdict() == Verdict.SUPPORTED) supported++;
            if (c.verdict() == Verdict.CONTRADICTED) contradicted++;
            if (c.gold() != Verdict.INSUFFICIENT) measured++;
            if (c.supportSource() == Source.NOISE_ONLY) exposed++;
            if (c.gold() == Verdict.CONTRADICTED) {
                conflicts++;
                if (c.supportSource() == Source.NOISE_ONLY) noiseErrors++;
            }
        }
        int total = claims.size();
        double faith = (double) supported / total;
        double relevance = scores.stream().mapToInt(Integer::intValue).sum() / (scores.size() * 5d);
        double exposure = (double) exposed / total;
        var metrics = new LinkedHashMap<String, Double>();
        metrics.put("忠实度", faith);
        metrics.put("未获支持率", (double) (total - supported) / total);
        metrics.put("上下文矛盾率", (double) contradicted / total);
        metrics.put("上下文相关性", relevance);
        metrics.put("回答相关性", answer / 5d);
        metrics.put("仅噪声支持率", exposure);
        if (reference) {
            metrics.put("参考可判率", (double) measured / total);
            if (measured > 0) {
                metrics.put("已判参考冲突率", (double) conflicts / measured);
                metrics.put(measured == total ? "噪声致错率" : "噪声致错率下界", (double) noiseErrors / total);
            }
        }
        var failures = new ArrayList<String>();
        if (contradicted > 0) failures.add("回答与所引片段存在明确矛盾，请复核对应断言");
        if (conflicts > 0) failures.add("回答与独立参考冲突，请复核适用范围与时效");
        if (faith < policy.minFaithfulness()) failures.add("有依据的断言比例低于门槛");
        if (relevance < policy.minContext()) failures.add("上下文平均相关性低于门槛");
        if (exposure > policy.maxNoise()) failures.add("完全依赖低相关片段的断言比例超过上限");
        var detail =
                new Summary(
                        List.copyOf(scores),
                        answer,
                        claims,
                        supported,
                        contradicted,
                        total - supported - contradicted,
                        conflicts,
                        noiseErrors,
                        reference);
        return new Assessment(failures.isEmpty(), metrics, failures, detail);
    }

    /**
     * Require ordered, non-overlapping answer excerpts, not free rewrites. Reject skipped negation.
     */
    private static final class AnswerCursor {
        private static final Pattern DELIMITERS = Pattern.compile("[\\p{Z}\\s，。；？！、：,.;!?:]+");
        private static final Pattern CLAUSE = Pattern.compile("[，。；？！;!?\\n\\r]|[,.]\\s+");
        private final Set<String> seen = new HashSet<>();
        private final String answer;
        private int position;

        AnswerCursor(String answer) {
            this.answer = answer;
        }

        int match(String text) {
            int at = answer.indexOf(text, position);
            if (!meaningful(text) || at < 0 || !gap(position, at)) throw invalid("断言须按原顺序逐字覆盖回答");
            if (position > 0 && !separated(at)) throw invalid("请勿将一个连续词或数字拆为多条断言");
            String core = text.strip();
            int right = core.length();
            while (right > 0 && "，。；？！、：,.;!?:".indexOf(core.charAt(right - 1)) >= 0) right--;
            core = core.substring(0, right);
            if (CLAUSE.matcher(core).find()) throw invalid("请将多个分句拆为独立断言");
            // Keep interior decimal points and time separators distinct from punctuation at
            // boundaries.
            String key = RuleEvaluator.normalize(core).replace(" ", "");
            if (key.isEmpty() || !seen.add(key)) throw invalid("断言重复或为空");
            position = at + text.length();
            return at;
        }

        private boolean separated(int at) {
            if (at == position) {
                char before = answer.charAt(position - 1);
                if (!Character.isWhitespace(before) && "，。；？！、：,.;!?:".indexOf(before) < 0)
                    return false;
            }
            // A punctuation mark between two digits can be part of a decimal, time or grouping.
            int left = at - 1;
            if (".,:".indexOf(answer.charAt(left)) >= 0
                    && left > 0
                    && Character.isDigit(answer.charAt(left - 1))
                    && Character.isDigit(answer.charAt(at))) return false;
            return true;
        }

        private boolean gap(int start, int end) {
            return start == end || DELIMITERS.matcher(answer).region(start, end).matches();
        }

        void finish() {
            if (!gap(position, answer.length())) throw invalid("断言遗漏回答末尾内容");
        }
    }

    private static boolean meaningful(String s) {
        return s.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    private static void fields(JsonNode row, String... keys) {
        if (row == null || !row.isObject() || row.size() != keys.length)
            throw invalid("结构字段不完整或存在多余字段");
        for (String key : keys) if (!row.hasNonNull(key)) throw invalid("缺少必要字段");
    }

    private static int integer(JsonNode value, int max) {
        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.intValue() < 1
                || value.intValue() > max) throw invalid("评分或引用序号越界，须为范围内整数");
        return value.intValue();
    }

    private static String string(JsonNode value, int limit) {
        if (!value.isTextual() || value.textValue().length() > limit) throw invalid("文字字段类型或长度不合法");
        return value.textValue();
    }

    private static Verdict verdict(JsonNode node) {
        return switch (string(node, 16)) {
            case "SUPPORTED" -> Verdict.SUPPORTED;
            case "CONTRADICTED" -> Verdict.CONTRADICTED;
            case "INSUFFICIENT" -> Verdict.INSUFFICIENT;
            default -> throw invalid("未知断言判定");
        };
    }

    private static Fault invalid(String reason) {
        return Fault.invalid("语义判定无效，" + reason);
    }
}
