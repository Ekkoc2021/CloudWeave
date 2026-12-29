package io.cloudweave.evaluation;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;

import java.util.*;

/**
 * One changed execution field per trial. Never expose or accept the agent's unrestricted
 * configuration.
 */
final class AgentVariants {
    record Proposal(
            String field, String operation, String before, String after, String hypothesis) {}

    private record Trial(Proposal edit, AgentSpec spec) {}

    private static final List<String> SUFFIXES =
            List.of("仅在证据充分时给出结论，缺少依据时说明缺口并请求澄清。", "先直接回答问题，再列出支持结论的最少必要事实。");

    private AgentVariants() {}

    static List<Proposal> generate(AgentSpec base) {
        return options(base).stream().map(Trial::edit).toList();
    }

    static Proposal match(AgentSpec base, AgentSpec candidate) {
        var actual =
                variant(
                        candidate,
                        base.name(),
                        base.description(),
                        candidate.timeoutSeconds(),
                        candidate.topK(),
                        candidate.instructions(),
                        candidate.modelRef());
        for (var trial : options(base)) if (trial.spec().equals(actual)) return trial.edit();
        // The caller obtained both snapshots from the authorized project catalog.
        // Only an already published, pinned alternative model may enter the comparison.
        if (!Objects.equals(base.modelRef(), candidate.modelRef())
                && candidate.modelRef() != null
                && candidate.modelRef().matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}")
                && variant(
                                base,
                                base.name(),
                                base.description(),
                                base.timeoutSeconds(),
                                base.topK(),
                                base.instructions(),
                                candidate.modelRef())
                        .equals(actual)) {
            return new Proposal(
                    "modelRef",
                    "USE_TESTED_VERSION",
                    version(base.modelRef()),
                    "候选发布快照的模型 " + version(candidate.modelRef()),
                    "对照已授权的模型版本，复核质量、费用及回退路由");
        }
        throw Fault.invalid("候选必须是一个允许的单项变更。请按生成方案实验，或仅替换已发布的明确模型版本");
    }

    private static String version(String ref) {
        return ref != null && ref.matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}")
                ? "v" + ref.substring(ref.indexOf('@') + 1)
                : "默认路由";
    }

    private static List<Trial> options(AgentSpec base) {
        List<Trial> result = new ArrayList<>();
        for (int step : new int[] {-1, 1}) {
            int timeout = base.timeoutSeconds() + step * 5;
            if (timeout >= 5 && timeout <= 100) {
                var change =
                        new Proposal(
                                "timeoutSeconds",
                                "REPLACE",
                                String.valueOf(base.timeoutSeconds()),
                                String.valueOf(timeout),
                                step < 0 ? "缩短等待上限，复核超时失败率" : "给慢请求更多时间，核对尾延迟和成本");
                result.add(
                        new Trial(
                                change,
                                variant(
                                        base,
                                        base.name(),
                                        base.description(),
                                        timeout,
                                        base.topK(),
                                        base.instructions(),
                                        base.modelRef())));
            }
            int topK = base.topK() + step;
            if (base.grounded() && topK >= 1 && topK <= 10) {
                var change =
                        new Proposal(
                                "topK",
                                "REPLACE",
                                String.valueOf(base.topK()),
                                String.valueOf(topK),
                                step < 0 ? "减少候选片段，检查召回损失" : "扩大召回窗口，复核噪声和费用");
                result.add(
                        new Trial(
                                change,
                                variant(
                                        base,
                                        base.name(),
                                        base.description(),
                                        base.timeoutSeconds(),
                                        topK,
                                        base.instructions(),
                                        base.modelRef())));
            }
        }
        for (String suffix : SUFFIXES) {
            String instructions = base.instructions() + "\n" + suffix;
            if (instructions.length() > 8000 || base.instructions().contains(suffix)) continue;
            var change =
                    new Proposal(
                            "instructions",
                            "APPEND_LINE",
                            "保留原文",
                            suffix,
                            "原提示词后追加换行和此句，验证误答与拒答是否改善");
            result.add(
                    new Trial(
                            change,
                            variant(
                                    base,
                                    base.name(),
                                    base.description(),
                                    base.timeoutSeconds(),
                                    base.topK(),
                                    instructions,
                                    base.modelRef())));
        }
        return result;
    }

    /** Rebuilding the record makes new execution fields a compile-time review point. */
    private static AgentSpec variant(
            AgentSpec base,
            String name,
            String description,
            int timeout,
            int topK,
            String instructions,
            String model) {
        return new AgentSpec(
                name,
                description,
                instructions,
                base.mode(),
                base.knowledgeBase(),
                topK,
                base.historyTurns(),
                timeout,
                base.tools(),
                base.skill(),
                base.inputNames(),
                model,
                base.requiredTools(),
                base.policyRef(),
                base.limits(),
                base.skillRef(),
                base.retrievalRef(),
                base.memoryRef(),
                base.studio(),
                base.apiOutput());
    }
}
