package io.cloudweave.catalog;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import jakarta.validation.constraints.*;
import java.util.List;

public record AgentSpec(@NotBlank @Size(max=80) String name, @NotNull @Size(max=400) String description,
                        @NotBlank @Size(max=8000) String instructions, @NotNull Mode mode, String knowledgeBase,
                        @Min(1) @Max(10) int topK, @Min(0) @Max(10) int historyTurns,
                        @Min(5) @Max(100) int timeoutSeconds, @Size(max=6) List<@NotBlank String> tools,
                        @Size(max=4000) String skill) {
    public enum Mode { CHAT, RAG, AGENT }
    public AgentSpec {
        tools = tools == null ? List.of() : List.copyOf(tools);
        skill = skill == null ? "" : skill.strip();
    }
    void check() {
        if (mode == Mode.RAG) Json.key(knowledgeBase);
        if (mode != Mode.RAG && knowledgeBase != null) throw Fault.invalid("请选择知识库问答模板");
        if ((mode == Mode.AGENT) != !tools.isEmpty()) throw Fault.invalid("工具型应用必须绑定工具，其他模板不接受工具");
        if (tools.stream().distinct().count() != tools.size()) throw Fault.invalid("工具重复");
        tools.forEach(Json::key);
    }
}
