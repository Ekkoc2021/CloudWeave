package io.cloudweave.evaluation;

import io.cloudweave.evaluation.EvalModel.*;

import java.util.*;

/** Scores observed actions, never model-internal reasoning or an unobserved protocol exchange. */
final class BehaviorEvaluator extends RuleEvaluator {
    @Override
    public List<Metric> evaluate(Question q, Trace t) {
        if (!completed(t))
            return unavailable("无有效回答", "tools", "planning", "skills", "memory", "memoryUse");
        var out = new ArrayList<Metric>();
        out.add(selection("tools", q.tools(), t.tools()));
        out.add(order(q.tools(), t.tools()));
        out.add(selection("skills", q.skills(), t.skills()));
        var labels = labels(q.memories());
        if (labels.isEmpty()) {
            out.addAll(unavailable("未标注意图记住的事实", "memory", "memoryUse"));
        } else {
            if (t.memories() == null) out.add(missing("memory", "未采集记忆轨迹"));
            else {
                var memories = t.memories().stream().map(RuleEvaluator::normalize).toList();
                int hits =
                        (int)
                                labels.stream()
                                        .filter(
                                                l ->
                                                        memories.stream()
                                                                .anyMatch(m -> contains(m, l)))
                                        .count();
                out.add(ratio("memory", hits, labels.size(), "召回记录命中目标事实"));
            }
            var answer = normalize(t.answer());
            int hits = (int) labels.stream().filter(l -> contains(answer, l)).count();
            out.add(ratio("memoryUse", hits, labels.size(), "回答包含目标事实，无法证明其来自记忆"));
        }
        return out;
    }

    private Metric selection(String key, List<String> expected, List<String> observed) {
        if (expected.isEmpty()) return missing(key, "未标注，使用单项 - 明确要求不触发");
        if (observed == null) return missing(key, "未采集触发记录");
        if (expected.equals(List.of("-")))
            return check(key, observed.isEmpty(), "按要求未触发", "出现意外触发");
        var remaining = new HashMap<String, Integer>();
        for (var item : expected) remaining.merge(item, 1, Integer::sum);
        int matches = 0;
        for (var item : observed) {
            int count = remaining.getOrDefault(item, 0);
            if (count > 0) {
                matches++;
                remaining.put(item, count - 1);
            }
        }
        int missed = expected.size() - matches;
        int extra = observed.size() - matches;
        return new Metric(
                key,
                2d * matches / (expected.size() + observed.size()),
                "触发 F1，命中 " + matches + "，遗漏 " + missed + "，多余 " + extra);
    }

    // A single LCS row accounts for omissions, extras and reordering without a quadratic table.
    private Metric order(List<String> expected, List<String> observed) {
        if (expected.isEmpty() || expected.equals(List.of("-")) || observed == null)
            return missing("planning", "缺少预期顺序或工具轨迹");
        int[] lengths = new int[observed.size() + 1];
        for (String item : expected) {
            int diagonal = 0;
            for (int j = 1; j < lengths.length; j++) {
                int prior = lengths[j];
                lengths[j] =
                        item.equals(observed.get(j - 1))
                                ? diagonal + 1
                                : Math.max(prior, lengths[j - 1]);
                diagonal = prior;
            }
        }
        return ratio(
                "planning",
                lengths[observed.size()],
                Math.max(expected.size(), observed.size()),
                "工具最长公共子序列占比，仅衡量执行顺序");
    }
}
