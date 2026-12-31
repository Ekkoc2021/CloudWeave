package io.cloudweave.evaluation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.Fault;

import org.springframework.stereotype.Component;

import java.util.*;

/** One independent judge pass. Policy and identifying fields never enter the judge payload. */
@Component
final class SemanticProbe implements ProbeDefinition<SemanticProbe.Input> {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Input(
            String caseId,
            String question,
            String answer,
            List<String> contexts,
            String reference,
            Double minFaithfulness,
            Double minContext,
            Integer noiseBelow,
            Double maxNoise) {}

    record Data(String question, String answer, List<String> contexts, String reference) {}

    @Override
    public String kind() {
        return "SEMANTIC";
    }

    @Override
    public String title() {
        return "RAG 语义事实核验";
    }

    @Override
    public String hint() {
        return "提交可外发的脱敏问答和有序原文片段，或选一个完整回放批次，仅保留 caseId 与门槛。引用从 1 编号，参考答案可省略。";
    }

    @Override
    public Class<Input> inputType() {
        return Input.class;
    }

    @Override
    public Input example() {
        return new Input(
                null,
                "东区修复期限和费用？",
                "东区修复时限为24小时，免收上门费。",
                List.of("东区修复时限为24小时。", "东区免收上门费。", "西区可办理移机。"),
                "东区修复时限为24小时，免收上门费。",
                1.0,
                .6,
                3,
                0.0);
    }

    @Override
    public String system() {
        return ProbePrompts.text(kind());
    }

    @Override
    public Data prepare(Input input, EvaluationContext context) {
        if (input == null
                || !fraction(input.minFaithfulness())
                || input.minFaithfulness() == 0
                || !fraction(input.minContext())
                || !fraction(input.maxNoise())
                || input.noiseBelow() == null
                || input.noiseBelow() < 2
                || input.noiseBelow() > 5)
            throw Fault.invalid("须设置忠实度下限 (0,1]、上下文相关性下限和噪声暴露上限 [0,1]，噪声分界为 2 至 5");
        Data d;
        if (context.jobs().isEmpty()) {
            if (input.caseId() != null) throw Fault.invalid("按题号核验需关联一个完整回放批次");
            d = new Data(input.question(), input.answer(), input.contexts(), input.reference());
        } else {
            if (context.jobs().size() != 1
                    || input.caseId() == null
                    || input.question() != null
                    || input.answer() != null
                    || input.contexts() != null
                    || input.reference() != null) throw Fault.invalid("关联一个已完成回放批次时只允许提交题号和门槛");
            d = fromReplay(context, input.caseId());
        }
        EvalInputs.required(d.question(), 2000);
        EvalInputs.required(d.answer(), 2400);
        if (d.contexts() == null || d.contexts().isEmpty() || d.contexts().size() > 12)
            throw Fault.invalid("需提供 1 至 12 个有序原始证据片段");
        int size = 0;
        for (var passage : d.contexts()) size += EvalInputs.required(passage, 4000).length();
        if (size > 12000) throw Fault.invalid("证据片段总长度超过 12000 字符");
        if (d.reference() != null) EvalInputs.required(d.reference(), 3000);
        return new Data(d.question(), d.answer(), List.copyOf(d.contexts()), d.reference());
    }

    private static Data fromReplay(EvaluationContext context, String id) {
        var detail = context.jobs().getFirst();
        var job = detail.job();
        if (!job.complete()
                || !"REPLAY".equals(job.mode())
                || detail.samples().size() != job.total())
            throw Fault.invalid("需要完整回放轨迹，在线批次摘要不包含原始回答和证据");
        var suite = context.suites().get(job.suiteId());
        if (suite == null || !job.suiteId().equals(suite.id())) throw Fault.invalid("缺少批次对应的题集版本");
        var questions = suite.questions().stream().filter(q -> id.equals(q.id())).toList();
        var samples = detail.samples().stream().filter(s -> id.equals(s.trace().id())).toList();
        if (samples.size() != 1 || questions.size() != 1) throw Fault.invalid("题号须唯一匹配问题及回放记录");
        var t = samples.getFirst().trace();
        var q = questions.getFirst();
        if (!"completed".equals(t.status())
                || t.contexts() == null
                || t.sources() == null
                || t.contexts().size() != t.sources().size())
            throw Fault.invalid("需成功回放且原文与来源逐条对应");
        return new Data(
                q.message(),
                t.answer(),
                t.contexts(),
                q.reference() == null || q.reference().isBlank() ? null : q.reference());
    }

    private static boolean fraction(Double x) {
        return x != null && x >= 0 && x <= 1;
    }

    @Override
    public Assessment interpret(Input input, EvaluationContext context, JsonNode reply) {
        return SemanticEvidence.check(prepare(input, context), input, reply);
    }
}
