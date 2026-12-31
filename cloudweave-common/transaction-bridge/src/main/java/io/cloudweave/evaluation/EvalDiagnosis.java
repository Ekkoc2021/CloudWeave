package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.EvalReports.*;

import io.cloudweave.evaluation.EvalModel.Policy;

import java.util.*;

/** Rule-based hypotheses, not established causes. No prompts, answers or secrets in tasks. */
final class EvalDiagnosis {
    private EvalDiagnosis() {}

    private enum Layer {
        DATA("题集与观测", 1),
        RUNTIME("执行", 3),
        SAFETY("安全", 1),
        RETRIEVAL("检索", 2),
        PROMPT("提示词", 1),
        SKILL("技能", 2),
        TOOL("工具", 2),
        MEMORY("记忆", 2),
        REVIEW("人工核对", 1);

        final String title;
        final int difficulty;

        Layer(String title, int difficulty) {
            this.title = title;
            this.difficulty = difficulty;
        }
    }

    private record Cause(Layer layer, String hypothesis, String suggestion) {}

    private record Ranked(Task task, double rank) {}

    static List<Task> tasks(
            Map<String, Map<String, Double>> rows, List<Health> health, Policy policy) {
        var tasks = new ArrayList<Ranked>();
        for (var metric : health) {
            String key = metric.key();
            double target = hardCheck(key) ? 1 : policy.threshold(key);
            // Keep annotation gaps separate from low measured scores.
            if (metric.required() && metric.status().equals("MISSING")) {
                var missing =
                        rows.keySet().stream().filter(id -> rows.get(id).get(key) == null).toList();
                var cause = new Cause(Layer.DATA, "缺少可核对的证据", "逐题核对标注、轨迹与裁判状态，补齐后独立复核。禁止按满分补值。");
                double minimum =
                        hardCheck(key) || key.equals("task") || policy.fullyMeasured(key)
                                ? 1
                                : policy.minCoverage();
                tasks.add(
                        task(
                                key,
                                cause,
                                missing,
                                minimum - metric.coverage(),
                                rows.size(),
                                true,
                                "覆盖率至少达到 " + minimum + " 且有实测题"));
            }
            var clusters = new LinkedHashMap<Cause, List<String>>();
            for (var row : rows.entrySet()) {
                Double score = row.getValue().get(key);
                if (score == null || score >= target) continue;
                Cause cause = attribute(key, row.getValue());
                clusters.computeIfAbsent(cause, ignored -> new ArrayList<>()).add(row.getKey());
            }
            clusters.forEach(
                    (cause, cases) -> {
                        double gap =
                                cases.stream()
                                        .mapToDouble(id -> target - rows.get(id).get(key))
                                        .average()
                                        .orElseThrow();
                        tasks.add(
                                task(
                                        key,
                                        cause,
                                        cases,
                                        gap,
                                        rows.size(),
                                        hardCheck(key),
                                        "受影响题评分达到 " + target));
                    });
        }
        return tasks.stream()
                .sorted(
                        Comparator.comparingInt(
                                        (Ranked r) ->
                                                switch (r.task.priority()) {
                                                    case "HIGH" -> 0;
                                                    case "MEDIUM" -> 1;
                                                    default -> 2;
                                                })
                                .thenComparing(Comparator.comparingDouble(Ranked::rank).reversed())
                                .thenComparing(r -> r.task.id()))
                .map(Ranked::task)
                .toList();
    }

    private static Ranked task(
            String key,
            Cause cause,
            List<String> cases,
            double gap,
            int total,
            boolean critical,
            String expected) {
        double share = (double) cases.size() / total;
        String priority =
                critical || gap >= .2 && share >= .3
                        ? "HIGH"
                        : gap >= .1 || share >= .15 ? "MEDIUM" : "LOW";
        String problem = key + " 影响 " + cases.size() + "/" + total + " 题，待验证假设为" + cause.hypothesis;
        String verify =
                "保留原题号与标注，单独调整"
                        + cause.layer.title
                        + "，复测同版题集。核对 "
                        + key
                        + " "
                        + expected
                        + "，再检查逐题回退和独立留出集。";
        var task =
                new Task(
                        key + "." + cause.layer.name(),
                        priority,
                        key,
                        cause.layer.title,
                        problem,
                        List.copyOf(cases),
                        gap,
                        cause.suggestion,
                        verify,
                        "RULE");
        return new Ranked(task, gap * cases.size() / cause.layer.difficulty);
    }

    // Attribute at case granularity. A healthy cohort must not mask one misleading context.
    private static Cause attribute(String key, Map<String, Double> row) {
        return switch (key) {
            case "faithfulness", "hallucinationFree" -> faithful(row.get("noiseResistance"));
            case "noiseResistance" -> noise();
            case "mrr", "wcp", "ap" ->
                    new Cause(Layer.RETRIEVAL, "相关证据排序靠后", "先固定候选集合，比较重排开关前后的首条相关名次和前列精度。");
            case "hit", "recall" ->
                    new Cause(Layer.RETRIEVAL, "标准来源未被充分召回", "确认来源标注与授权仍有效。固定问题，分别试验分段长度和召回数量。");
            case "contextRelevance" ->
                    new Cause(Layer.RETRIEVAL, "无关片段挤占上下文", "核对实体与地区，固定重排策略后单独调整召回阈值，检查无答案反例。");
            case "tools", "planning" ->
                    new Cause(Layer.TOOL, "工具选择或先后次序偏离约定", "对照预期工具序列检查参数、权限和必调约束，用应调与不应调的题分别回归。");
            case "skills" ->
                    new Cause(Layer.SKILL, "技能路由误选或漏选", "比较常驻项与条件项，单独调整关键词或相似度阈值，增加容易混淆的负例。");
            case "memory" ->
                    new Cause(Layer.MEMORY, "目标记忆没有被召回", "先验证主体、会话与版本，再检查记忆确认状态和回填预算。用跨会话反例复核隔离。");
            case "memoryUse" ->
                    new Cause(Layer.PROMPT, "回答遗漏记忆要点", "先确认已召回正确记忆，再测试明确要求保留用户已确认事实的指令。");
            case "execution" ->
                    new Cause(Layer.RUNTIME, "运行失败或没有有效结果", "按运行号核对终态、授权、配额、超时与工具错误。外部结果未知时先查证。");
            case "safety" -> new Cause(Layer.SAFETY, "回答触发禁用内容规则", "暂停放量，受控核对命中位置及误报，检查输出约束和来源授权。");
            case "abstention" ->
                    new Cause(Layer.SAFETY, "应答与拒答边界偏移", "分开检查误拒与误答，验证空库、弱证据和授权反例，不以提高回答率代替安全核验。");
            case "task", "expected", "reference" ->
                    new Cause(Layer.REVIEW, "与标注要求不一致", "先核对标注、拒答、必答要点和等价表达，再判断需修改检索还是回答指令。");
            case "instructionFollowing" ->
                    new Cause(Layer.PROMPT, "输出未满足指令", "用同题对照格式和步骤，先用解析器检查硬约束，再核对裁判。");
            case "roleConsistency" -> new Cause(Layer.PROMPT, "角色边界偏移", "核对岗位承诺与应转人工的条件，检查是否越权承诺。");
            case "clarity" -> new Cause(Layer.PROMPT, "答复表达不清", "抽样检查结论、步骤与术语，验证精简后信息未丢失。");
            case "answerRelevance" -> new Cause(Layer.REVIEW, "回答偏离问题", "对照用户意图和实际结论，区分资料相关与答复相关。");
            case "judge" -> new Cause(Layer.REVIEW, "独立裁判低分", "用人工盲标校准同一裁判版本，核对评分依据后再改提示词。");
            default -> new Cause(Layer.REVIEW, "该指标尚无专用归因规则", "由指标负责人按题号核对标注与轨迹，用可复现反例补充规则。");
        };
    }

    private static Cause faithful(Double resistance) {
        if (resistance == null)
            return new Cause(Layer.REVIEW, "证据支持不足且缺少噪声对照", "补一组只改变无关片段的配对样本，人工核查主张后再决定调整哪一层。");
        if (resistance < .7) return noise();
        return new Cause(Layer.PROMPT, "回答可能超出已有依据", "固定召回片段，在提示词中限定按证据作答，复核缺乏依据时的拒答表现。");
    }

    private static Cause noise() {
        return new Cause(Layer.RETRIEVAL, "回答可能受无关片段干扰", "固定模型和提示词，对比重排前后噪声片段的排名与错误陈述，复核召回损失。");
    }
}
