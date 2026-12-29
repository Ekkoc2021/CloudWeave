package io.cloudweave.catalog;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.List;

public record AgentSpec(
        @NotBlank @Size(max = 80) String name,
        @NotNull @Size(max = 400) String description,
        @NotBlank @Size(max = 8000) String instructions,
        @NotNull Mode mode,
        String knowledgeBase,
        @Min(1) @Max(10) int topK,
        @Min(0) @Max(10) int historyTurns,
        @Min(5) @Max(100) int timeoutSeconds,
        @Size(max = 32) List<@NotBlank String> tools,
        @Size(max = 4000) String skill,
        @Size(max = 32) List<@NotBlank String> inputNames,
        @Size(max = 86) String modelRef,
        @Size(max = 4) List<@NotBlank String> requiredTools,
        @Size(max = 86) String policyRef,
        @Valid RunLimits limits,
        @Size(max = 86) String skillRef,
        @Size(max = 86) String retrievalRef,
        @Size(max = 86) String memoryRef,
        @Valid StudioSpec studio,
        @Valid ApiOutput apiOutput) {

    public AgentSpec(
            String name,
            String description,
            String instructions,
            Mode mode,
            String knowledgeBase,
            int topK,
            int historyTurns,
            int timeoutSeconds,
            List<String> tools,
            String skill,
            List<String> inputNames,
            String modelRef,
            List<String> requiredTools,
            String policyRef,
            RunLimits limits,
            String skillRef,
            String retrievalRef,
            String memoryRef,
            StudioSpec studio) {
        this(
                name,
                description,
                instructions,
                mode,
                knowledgeBase,
                topK,
                historyTurns,
                timeoutSeconds,
                tools,
                skill,
                inputNames,
                modelRef,
                requiredTools,
                policyRef,
                limits,
                skillRef,
                retrievalRef,
                memoryRef,
                studio,
                null);
    }

    public ApiOutput outputPolicy() {
        return apiOutput == null ? ApiOutput.DEFAULT : apiOutput;
    }

    public AgentSpec(
            @NotBlank @Size(max = 80) String name,
            @NotNull @Size(max = 400) String description,
            @NotBlank @Size(max = 8000) String instructions,
            @NotNull Mode mode,
            String knowledgeBase,
            @Min(1) @Max(10) int topK,
            @Min(0) @Max(10) int historyTurns,
            @Min(5) @Max(100) int timeoutSeconds,
            @Size(max = 32) List<@NotBlank String> tools,
            @Size(max = 4000) String skill,
            @Size(max = 32) List<@NotBlank String> inputNames,
            @Size(max = 86) String modelRef,
            @Size(max = 4) List<@NotBlank String> requiredTools,
            @Size(max = 86) String policyRef,
            @Valid RunLimits limits,
            @Size(max = 86) String skillRef,
            @Size(max = 86) String retrievalRef,
            @Size(max = 86) String memoryRef) {
        this(
                name,
                description,
                instructions,
                mode,
                knowledgeBase,
                topK,
                historyTurns,
                timeoutSeconds,
                tools,
                skill,
                inputNames,
                modelRef,
                requiredTools,
                policyRef,
                limits,
                skillRef,
                retrievalRef,
                memoryRef,
                null);
    }

    public boolean routed() {
        return studio != null && !studio.skills().isEmpty();
    }

    public DiscoveryPlan discovery() {
        return studio == null ? null : studio.discovery();
    }

    public Delegate delegate() {
        return studio == null ? null : studio.delegate();
    }

    public boolean structured() {
        return studio != null && studio.structured();
    }

    public AgentSpec(
            String name,
            String description,
            String instructions,
            Mode mode,
            String knowledgeBase,
            int topK,
            int historyTurns,
            int timeoutSeconds,
            List<String> tools,
            String skill,
            List<String> inputNames) {
        this(
                name,
                description,
                instructions,
                mode,
                knowledgeBase,
                topK,
                historyTurns,
                timeoutSeconds,
                tools,
                skill,
                inputNames,
                null,
                List.of(),
                null,
                null,
                null,
                null,
                null);
    }

    public boolean usesHistory() {
        return (mode == Mode.CHAT || mode == Mode.COMPOSED) && historyTurns > 0;
    }

    public boolean usesTools() {
        return !tools.isEmpty();
    }

    public boolean grounded() {
        return knowledgeBase != null;
    }

    public enum Mode {
        CHAT,
        RAG,
        AGENT,
        COMPOSED
    }

    public AgentSpec {
        limits = limits == null ? new RunLimits(null, null) : limits;
        requiredTools = requiredTools == null ? List.of() : List.copyOf(requiredTools);
        tools = tools == null ? List.of() : List.copyOf(tools);
        inputNames = inputNames == null ? List.of() : List.copyOf(inputNames);
        skill = skill == null ? "" : skill.strip();
    }

    void check() {
        outputPolicy().check();
        if (studio != null) studio.check(this);
        if (tools.size() > 6
                && (discovery() == null || discovery().tools() == DiscoveryPlan.Match.KEYWORD))
            throw Fault.invalid("超过六个工具时请启用向量或混合发现，避免一次发送全部工具");
        if (tools.contains(Delegate.TOOL) != (delegate() != null))
            throw Fault.invalid("子应用与 delegate_agent 工具须同时绑定");
        if (memoryRef != null
                && (!usesHistory()
                        || !memoryRef.matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}")))
            throw Fault.invalid("记忆模板需要开启历史并指定准确版本");
        if (retrievalRef != null
                && (!grounded()
                        || !retrievalRef.matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}")))
            throw Fault.invalid("检索策略需要绑定知识库并指定准确版本");
        if (skillRef != null
                && (!skillRef.matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}")
                        || !skill.isEmpty())) throw Fault.invalid("请绑定一个明确的 Skill 版本，不能与内联规范同时使用");
        if (mode == Mode.RAG || grounded()) Json.key(knowledgeBase);
        if (mode != Mode.COMPOSED) {
            if (mode != Mode.RAG && grounded()) throw Fault.invalid("请选择知识问答或自由组合");
            if ((mode == Mode.AGENT) != usesTools()) throw Fault.invalid("工具模板必须选择工具，其他基础模板不支持工具");
        }
        if (requiredTools.size() > limits.toolCalls()) throw Fault.invalid("必调工具数量不能超过本轮工具调用上限");
        if (requiredTools.stream().distinct().count() != requiredTools.size()
                || !tools.containsAll(requiredTools)) throw Fault.invalid("必调工具必须唯一且已授权");
        if (tools.stream().distinct().count() != tools.size()) throw Fault.invalid("工具重复");
        tools.forEach(Json::key);
        if (inputNames.stream().distinct().count() != inputNames.size()
                || inputNames.stream().anyMatch(n -> !n.matches("[A-Za-z][A-Za-z0-9_]{0,47}")))
            throw Fault.invalid("参数名必须唯一，以英文字母开头，仅支持字母、数字和下划线，最多 48 位");
    }
}
