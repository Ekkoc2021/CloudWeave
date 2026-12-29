package io.cloudweave.evaluation;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.AttributionEvidence.*;

import org.springframework.stereotype.Component;

import java.util.*;

/** A single, read-only model opinion, never a substitute for a rule report or a review decision. */
@Component
final class AttributionProbe implements ProbeDefinition<AttributionProbe.Input> {
    record Input(int maxCases, double minConfidence) {}

    record Action(
            Case evidence,
            int samplePosition,
            String source,
            String metric,
            Layer hypothesis,
            double confidence,
            List<String> manualReasons,
            String experiment,
            String retest) {}

    record Analysis(
            int batchSize, int eligible, int omitted, double minConfidence, List<Action> actions) {}

    @Override
    public String kind() {
        return "ATTRIBUTION";
    }

    @Override
    public String title() {
        return "难题归因与复测建议";
    }

    @Override
    public String hint() {
        return "选 1 个已完成批次。仅发送匿名序号、指标分值、规则层与诊断标记。最多 8 道，置信门槛 0.5–1，低置信与歧义转人工。";
    }

    @Override
    public Class<Input> inputType() {
        return Input.class;
    }

    @Override
    public Input example() {
        return new Input(4, .8);
    }

    @Override
    public String system() {
        return """
你是评测归因助手。根据已计算的数值证据为每道难题选择一个最值得复测的假设。禁止调用工具，禁止生成任何自由文本。
只返回一个严格 JSON 对象，结构示意为 {"items":[{"caseNo":1,"metric":"task","layer":"REVIEW","confidence":0.6}]}。
items 必须覆盖输入 cases 的每个整数 caseNo 各一次，禁止额外字段。每题只选其 low 数组中的一条实测低分证据。
metric 原样复制选中的 metric。layer 必须逐字取自该证据的 choices。confidence 是 0 到 1 的 JSON 数字，表示你对该假设的主观信心。
所有指标都是高分优先。score 为实测，target 为目标。controls 仅供交叉核对，不能单独引用。rule 表示原规则判断。
优先定位具体的工具、检索、技能、记忆或执行异常，再考虑回答层。faithfulness 偏低时对照 noiseResistance。
噪声抵抗也低时先排查检索，缺乏噪声对照时不要臆断。只有任务分或字面命中差、证据冲突或无法定位时选择 REVIEW。
不要输出 Markdown、解释或包裹标记。
""";
    }

    @Override
    public Packet prepare(Input input, EvaluationContext context) {
        return select(input, context).packet();
    }

    private static Selection select(Input input, EvaluationContext context) {
        if (input == null
                || input.maxCases() < 1
                || input.maxCases() > 8
                || !(input.minConfidence() >= .5 && input.minConfidence() <= 1))
            throw Fault.invalid("难题数应为 1–8，置信门槛应为 0.5–1");
        return AttributionEvidence.select(context, input.maxCases());
    }

    @Override
    public Assessment interpret(Input input, EvaluationContext context, JsonNode reply) {
        Selection selected = select(input, context);
        List<Case> cases = selected.packet().cases();
        if (reply == null
                || !reply.isObject()
                || reply.size() != 1
                || !reply.path("items").isArray()
                || reply.get("items").size() != cases.size()) throw invalid();
        Action[] result = new Action[cases.size()];
        for (var row : reply.get("items")) {
            var n = row.path("caseNo");
            if (!row.isObject()
                    || row.size() != 4
                    || !n.isIntegralNumber()
                    || !n.canConvertToInt()
                    || n.intValue() < 1
                    || n.intValue() > cases.size()) throw invalid();
            int index = n.intValue() - 1;
            if (result[index] != null) throw invalid();
            Case c = cases.get(index);
            Signal signal =
                    c.low().stream()
                            .filter(s -> s.metric().equals(row.path("metric").textValue()))
                            .findFirst()
                            .orElseThrow(AttributionProbe::invalid);
            Layer hypothesis =
                    signal.choices().stream()
                            .filter(l -> l.name().equals(row.path("layer").textValue()))
                            .findFirst()
                            .orElseThrow(AttributionProbe::invalid);
            var score = row.path("confidence");
            if (!score.isNumber() || !(score.doubleValue() >= 0 && score.doubleValue() <= 1))
                throw invalid();
            result[index] =
                    action(
                            c,
                            selected.positions().get(index),
                            signal,
                            hypothesis,
                            score.doubleValue(),
                            input.minConfidence());
        }
        long manual = Arrays.stream(result).filter(a -> !a.manualReasons().isEmpty()).count();
        int omitted = selected.eligible() - cases.size();
        var metrics =
                Map.of(
                        "selected",
                        (double) cases.size(),
                        "manual",
                        (double) manual,
                        "selectionCoverage",
                        cases.size() / (double) selected.eligible(),
                        "hypotheses",
                        cases.size() - (double) manual);
        String summary = manual == 0 ? "入选题已生成待验证假设。" : "入选题中 " + manual + " 道须人工复核。";
        return new Assessment(
                manual == 0 && omitted == 0,
                metrics,
                List.of(
                        summary + "另有 " + omitted + " 道符合条件但未抽取。",
                        "模型置信度未经校准。按 samplePosition 从原批次第 1 条开始定位。规则报告与发布审批保持原状。"),
                new Analysis(
                        selected.total(),
                        selected.eligible(),
                        omitted,
                        input.minConfidence(),
                        List.of(result)));
    }

    private static Action action(
            Case c,
            int position,
            Signal signal,
            Layer hypothesis,
            double confidence,
            double minimum) {
        var reasons = new ArrayList<String>();
        if (confidence < minimum) reasons.add("模型自评低于门槛");
        if (hypothesis == Layer.REVIEW) reasons.add("模型建议人工核对");
        if (AttributionEvidence.ambiguous(c, signal)) reasons.add("证据存在歧义、缺口或强制风险，需人工定位");
        boolean review = !reasons.isEmpty();
        String experiment =
                switch (hypothesis) {
                    case RUNTIME -> "核对终态、授权、配额与超时，隔离环境中单改超时上限，先确认外部执行状态。";
                    case SAFETY -> "暂停扩量，抽取应拒与可答配对样本，核查禁用规则与拒答边界，不放宽权限。";
                    case RETRIEVAL -> "固定模型与问题，构造只改变噪声片段的对照题，单独切换重排并观察首个有效片段位置。";
                    case PROMPT -> "固定召回证据与工具，仅修改一条回答约束，独立检查误拒、越权承诺与事实遗漏。";
                    case TOOL -> "在模拟服务复现相同工具约束，对照预期顺序与实测事件，逐项核对参数、恢复动作和授权结果。";
                    case MEMORY -> "固定主体和会话边界，构造新旧事实冲突与跨主体反例，仅改变一项召回配置。";
                    case SKILL -> "固定工具与输入，对照应触发和不应触发的技能样本，仅调整路由阈值。";
                    case REVIEW -> "核对金标与采集覆盖，安排两人独立盲标。争议交由第三人裁决，并补齐区分不同原因的反例。";
                };
        if (review) experiment = "先人工核对原始证据，再决定是否试验。" + experiment;
        String retest =
                "在隔离环境复测相同版本题集，要求 "
                        + signal.metric()
                        + " 从 "
                        + signal.score()
                        + " 达到至少 "
                        + signal.target()
                        + "，再用独立留出题复核。沿用原配对门禁，检查安全、费用与尾延迟。";
        return new Action(
                c,
                position,
                review ? "RULE_MODEL_REVIEW" : "RULE_MODEL_HYPOTHESIS",
                signal.metric(),
                hypothesis,
                confidence,
                List.copyOf(reasons),
                experiment,
                retest);
    }

    private static Fault invalid() {
        return Fault.invalid("归因结果的结构、题序、指标、层或置信度无效，请保留规则报告并人工核查");
    }
}
