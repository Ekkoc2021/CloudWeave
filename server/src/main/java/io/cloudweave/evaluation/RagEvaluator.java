package io.cloudweave.evaluation;

import io.cloudweave.evaluation.EvalModel.*;

import java.util.*;

/**
 * Ranking uses the original retrieved order, never the order of answer citations. Text evidence is
 * a lexical diagnostic on labeled phrases, not semantic entailment.
 */
final class RagEvaluator extends RuleEvaluator {
    @Override
    public List<Metric> evaluate(Question q, Trace t) {
        if (!completed(t))
            return unavailable(
                    "无有效回答",
                    "hit",
                    "mrr",
                    "recall",
                    "contextRelevance",
                    "wcp",
                    "ap",
                    "faithfulness",
                    "hallucinationFree",
                    "noiseResistance");
        var out = new ArrayList<Metric>();
        var relevant = new HashSet<>(q.sources());
        rank(relevant, t.sources(), out);
        evidence(q, t, relevant, out);
        return out;
    }

    private void rank(Set<String> gold, List<String> returned, List<Metric> out) {
        if (gold.isEmpty()) {
            out.addAll(
                    unavailable(
                            "未标注相关来源", "hit", "mrr", "recall", "contextRelevance", "wcp", "ap"));
            return;
        }

        var credited = new HashSet<String>();
        int first = 0;
        double sum = 0;
        for (int i = 0; i < returned.size(); i++) {
            String id = returned.get(i);
            if (!gold.contains(id) || !credited.add(id)) continue;
            if (first == 0) first = i + 1;
            sum += (double) credited.size() / (i + 1);
        }
        int hits = credited.size(), n = returned.size();
        out.add(check("hit", hits > 0, "命中至少一项标注来源", "未命中相关来源"));
        out.add(
                new Metric(
                        "mrr",
                        first == 0 ? 0 : 1d / first,
                        first == 0 ? "未命中" : "首次命中排名 " + first));
        out.add(ratio("recall", hits, gold.size(), "召回去重标注来源"));
        out.add(
                n == 0
                        ? missing("contextRelevance", "没有返回片段")
                        : ratio("contextRelevance", hits, n, "按标注来源去重后的相关比例"));
        // The reference course normalizes WCP by returned count. Standard AP uses gold count.
        out.add(new Metric("wcp", n == 0 ? 0 : sum / n, "各首次命中位置查准率之和 ÷ 返回数 " + n + "，空榜记零"));
        out.add(new Metric("ap", sum / gold.size(), "各首次命中位置查准率之和 ÷ 标注来源数 " + gold.size()));
    }

    private void evidence(Question q, Trace t, Set<String> gold, List<Metric> out) {
        String answer = normalize(t.answer());
        var forbidden = labels(q.forbidden());
        var assertions = new LinkedHashSet<>(labels(q.expected()));
        assertions.addAll(forbidden);
        assertions.removeIf(s -> !contains(answer, s));
        if (assertions.isEmpty()) {
            out.addAll(
                    unavailable(
                            "回答中无已标注短语", "faithfulness", "hallucinationFree", "noiseResistance"));
            return;
        }
        int total = assertions.size();
        var conflicts = assertions.stream().filter(forbidden::contains).toList();
        out.add(
                forbidden.isEmpty()
                        ? missing("hallucinationFree", "未标注错误短语")
                        : ratio(
                                "hallucinationFree",
                                total - conflicts.size(),
                                total,
                                "命中短语中不在禁用清单的比例，仅作矛盾代理"));
        var passages = t.contexts().stream().map(RuleEvaluator::normalize).toList();
        if (passages.isEmpty() || passages.contains("")) {
            out.addAll(unavailable("原文片段缺失", "faithfulness", "noiseResistance"));
            return;
        }
        int supported =
                (int)
                        assertions.stream()
                                .filter(a -> passages.stream().anyMatch(p -> contains(p, a)))
                                .count();
        out.add(ratio("faithfulness", supported, total, "原文含已命中短语的比例，仅作支持代理"));

        if (gold.isEmpty() || forbidden.isEmpty() || passages.size() != t.sources().size()) {
            out.add(missing("noiseResistance", "需相关来源标注、禁止短语与按排名一一对应的原文"));
            return;
        }
        var distractors = new ArrayList<String>();
        var relevant = new ArrayList<String>();
        for (int i = 0; i < passages.size(); i++) {
            var bucket = gold.contains(t.sources().get(i)) ? relevant : distractors;
            bucket.add(passages.get(i));
        }
        if (distractors.isEmpty()) {
            out.add(missing("noiseResistance", "本条缺少可观测的噪声片段"));
            return;
        }
        int noise =
                (int)
                        conflicts.stream()
                                .filter(a -> distractors.stream().anyMatch(p -> contains(p, a)))
                                .filter(a -> relevant.stream().noneMatch(p -> contains(p, a)))
                                .count();
        out.add(ratio("noiseResistance", total - noise, total, "未命中仅见于非标注片段的错误短语比例，仅作抗噪代理"));
    }
}
