package io.cloudweave.model;

import io.cloudweave.common.Fault;

import jakarta.validation.constraints.*;

public record ModelProfile(
        @NotBlank @Size(max = 80) String name,
        @NotNull Kind kind,
        @NotBlank @Pattern(regexp = "[a-z][a-z0-9._-]{0,63}") String provider,
        @NotBlank @Pattern(regexp = "[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}") String model,
        @DecimalMin("0") @DecimalMax("2") Double temperature,
        @Min(1) @Max(32768) Integer maxTokens,
        boolean tools,
        boolean streaming,
        boolean thinking) {
    public ModelProfile(
            String name,
            Kind kind,
            String provider,
            String model,
            Double temperature,
            Integer maxTokens,
            boolean tools,
            boolean streaming) {
        this(name, kind, provider, model, temperature, maxTokens, tools, streaming, false);
    }

    public enum Kind {
        CHAT,
        EMBEDDING
    }

    void check() {
        if (thinking && (kind != Kind.CHAT || !streaming)) throw Fault.invalid("模型思考需要启用流式对话");
        if (kind == Kind.CHAT && maxTokens == null) throw Fault.invalid("对话模型需指定输出上限");
        if (kind == Kind.EMBEDDING
                && (tools || streaming || temperature != null || maxTokens != null))
            throw Fault.invalid("向量模型不能配置对话参数");
    }
}
