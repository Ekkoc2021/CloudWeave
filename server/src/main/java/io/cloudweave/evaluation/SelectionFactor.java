package io.cloudweave.evaluation;

import io.cloudweave.catalog.*;
import io.cloudweave.common.Fault;
import io.cloudweave.knowledge.RetrievalProfile;
import io.cloudweave.model.ModelProfile;

import java.util.*;

/** Single-factor allowlist. All execution fields outside the selected factor remain frozen. */
enum SelectionFactor {
    MODEL("task"),
    TEMPERATURE("task"),
    MAX_TOKENS("task"),
    PROMPT("task"),
    SKILL("skills"),
    TOOL("tools"),
    MEMORY("memoryUse"),
    RAG("recall"),
    TOP_K("recall"),
    RERANK("mrr");

    final String metric;

    SelectionFactor(String metric) {
        this.metric = metric;
    }

    static final String PROMISE = "未获得明确工单证据时，不承诺修复时间，仅说明受理状态与下一步。";

    record Change(String field, String before, String after) {}

    Change verify(AgentSpec a, AgentSpec b, SelectionSnapshots.Data snapshots, String suffix) {
        boolean model = this == MODEL || this == TEMPERATURE || this == MAX_TOKENS;
        var target =
                new AgentSpec(
                        b.name(),
                        b.description(),
                        this == PROMPT ? b.instructions() : a.instructions(),
                        a.mode(),
                        this == RAG ? b.knowledgeBase() : a.knowledgeBase(),
                        this == TOP_K ? b.topK() : a.topK(),
                        a.historyTurns(),
                        a.timeoutSeconds(),
                        this == TOOL ? b.tools() : a.tools(),
                        this == SKILL ? b.skill() : a.skill(),
                        a.inputNames(),
                        model ? b.modelRef() : a.modelRef(),
                        a.requiredTools(),
                        a.policyRef(),
                        a.limits(),
                        this == SKILL ? b.skillRef() : a.skillRef(),
                        this == RERANK ? b.retrievalRef() : a.retrievalRef(),
                        a.memoryRef(),
                        this == SKILL ? b.studio() : a.studio(),
                        a.apiOutput());
        if (!target.equals(b)) throw invalid();
        return switch (this) {
            case MODEL, TEMPERATURE, MAX_TOKENS ->
                    model(
                            snapshots.models().get(a.modelRef()),
                            snapshots.models().get(b.modelRef()));
            case PROMPT -> {
                if (suffix == null
                        || a.instructions().contains(suffix)
                        || !b.instructions().equals(a.instructions() + "\n" + suffix))
                    throw invalid();
                yield new Change("instructions", "沿用上一版", "仅追加核准单句");
            }
            case TOOL -> toggle("tools", a.tools(), b.tools());
            case SKILL -> skill(a, b);
            case RAG -> onOff("knowledgeBase", a.grounded(), b.grounded());
            case MEMORY -> throw invalid();
            case TOP_K -> {
                if (!a.grounded() || a.topK() == b.topK() || b.topK() < 1 || b.topK() > 10)
                    throw invalid();
                yield new Change("topK", String.valueOf(a.topK()), String.valueOf(b.topK()));
            }
            case RERANK ->
                    rerank(
                            snapshots.retrieval().get(a.retrievalRef()),
                            snapshots.retrieval().get(b.retrievalRef()));
        };
    }

    private Change model(ModelProfile a, ModelProfile b) {
        if (a == null
                || b == null
                || a.kind() != ModelProfile.Kind.CHAT
                || b.kind() != ModelProfile.Kind.CHAT) throw invalid();
        var expected =
                new ModelProfile(
                        b.name(),
                        a.kind(),
                        this == MODEL ? b.provider() : a.provider(),
                        this == MODEL ? b.model() : a.model(),
                        this == TEMPERATURE ? b.temperature() : a.temperature(),
                        this == MAX_TOKENS ? b.maxTokens() : a.maxTokens(),
                        a.tools(),
                        a.streaming(),
                        a.thinking());
        if (!expected.equals(b)) throw invalid();
        return switch (this) {
            case TEMPERATURE -> numeric("temperature", a.temperature(), b.temperature());
            case MAX_TOKENS -> numeric("maxTokens", a.maxTokens(), b.maxTokens());
            case MODEL -> {
                if (a.provider().equals(b.provider()) && a.model().equals(b.model()))
                    throw invalid();
                yield new Change("provider/model", "原版固定模型", "候选固定模型");
            }
            default -> throw invalid();
        };
    }

    private static Change numeric(String field, Number before, Number after) {
        if (before == null || after == null || before.equals(after)) throw invalid();
        return new Change(field, before.toString(), after.toString());
    }

    private static Change rerank(RetrievalProfile a, RetrievalProfile b) {
        if (a == null
                || b == null
                || a.mode() == b.mode()
                || !Set.of(a.mode(), b.mode())
                        .equals(Set.of(RetrievalProfile.Mode.HYBRID, RetrievalProfile.Mode.RERANK)))
            throw invalid();
        var expected =
                new RetrievalProfile(
                        b.name(),
                        b.mode(),
                        a.additionalBases(),
                        a.recallK(),
                        a.candidateK(),
                        a.vectorWeight(),
                        a.minSimilarity(),
                        a.minRerank(),
                        a.rerankFallback(),
                        a.headTail(),
                        a.summaryChars(),
                        a.hotSeconds(),
                        a.evidence());
        if (!expected.equals(b)) throw invalid();
        return new Change("retrieval.mode", a.mode().name(), b.mode().name());
    }

    private static Change skill(AgentSpec a, AgentSpec b) {
        if (Objects.equals(a.studio(), b.studio())) {
            if (a.skill().equals(b.skill()))
                return onOff("skillRef", a.skillRef() != null, b.skillRef() != null);
            if (a.skillRef() != null || b.skillRef() != null) throw invalid();
            return onOff("skill", !a.skill().isBlank(), !b.skill().isBlank());
        }
        var s = a.studio();
        if (s == null
                || b.studio() == null
                || !Objects.equals(a.skillRef(), b.skillRef())
                || !a.skill().equals(b.skill())) throw invalid();
        var expected =
                new StudioSpec(
                        s.input(),
                        s.output(),
                        s.template(),
                        b.studio().skills(),
                        s.perSkillTokens(),
                        s.totalSkillTokens(),
                        s.discovery(),
                        s.delegate(),
                        s.compactSkills(),
                        s.learning());
        if (!expected.equals(b.studio())) throw invalid();
        return toggle("studio.skills", s.skills(), b.studio().skills());
    }

    private static <T> Change toggle(String key, List<T> before, List<T> after) {
        var less = before.size() < after.size() ? before : after;
        var more = before.size() < after.size() ? after : before;
        if (more.size() != less.size() + 1
                || new HashSet<>(more).size() != more.size()
                || !more.stream().filter(less::contains).toList().equals(less)) throw invalid();
        return new Change(key, String.valueOf(before.size()), String.valueOf(after.size()));
    }

    private static Change onOff(String key, boolean a, boolean b) {
        if (a == b) throw invalid();
        return new Change(key, a ? "ON" : "OFF", b ? "ON" : "OFF");
    }

    private static Fault invalid() {
        return Fault.invalid("配置未形成允许的单项变化，请核对声明的因素、完整发布快照和固定配置版本");
    }
}
