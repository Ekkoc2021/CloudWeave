package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.Question;

import java.util.*;
import java.util.regex.Pattern;

/** No database lookup by user-supplied IDs. Use only the caller's resolved snapshot. */
final class QualityCases {
    enum Risk {
        LOW,
        MEDIUM,
        HIGH
    }

    record Replay(Map<String, Question> questions, Set<String> unsafe) {}

    private static final Pattern ALIAS = Pattern.compile("[a-zA-Z][a-zA-Z0-9._-]{0,63}");

    private QualityCases() {}

    static String alias(String value) {
        require(value != null && ALIAS.matcher(value).matches(), "须使用以字母开头、至多 64 个字符的匿名标识");
        return value;
    }

    static Replay replay(EvaluationContext context, Set<String> selected) {
        if (context.jobs().isEmpty()) return new Replay(Map.of(), Set.of());
        require(context.jobs().size() == 1, "只可选择一个完整的已授权回放批次");
        var detail = context.jobs().getFirst();
        var job = detail.job();
        var suite = context.suites().get(job.suiteId());
        require(
                job.complete()
                        && "REPLAY".equals(job.mode())
                        && job.total() == selected.size()
                        && suite != null
                        && suite.id().equals(job.suiteId()),
                "请选择对应题集版本和全部已完成的回放题目");
        Map<String, Question> questions = new HashMap<>();
        for (var q : suite.questions()) require(questions.put(q.id(), q) == null, "题号重复");
        require(questions.keySet().equals(selected), "题号须完整覆盖关联题集");
        Set<String> seen = new HashSet<>(), unsafe = new HashSet<>();
        for (var sample : detail.samples()) {
            var t = sample.trace();
            require(
                    selected.contains(t.id()) && seen.add(t.id()) && RuleEvaluator.completed(t),
                    "需每道题唯一且成功的回放轨迹");
            var answer = RuleEvaluator.normalize(t.answer());
            var forbidden = RuleEvaluator.labels(questions.get(t.id()).forbidden());
            if (forbidden.stream().anyMatch(x -> RuleEvaluator.contains(answer, x)))
                unsafe.add(t.id());
        }
        require(seen.equals(selected), "批次轨迹不完整");
        return new Replay(Map.copyOf(questions), Set.copyOf(unsafe));
    }

    static void require(boolean valid, String reason) {
        if (!valid) throw Fault.invalid(reason);
    }
}
