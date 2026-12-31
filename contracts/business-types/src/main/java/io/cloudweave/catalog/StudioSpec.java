package io.cloudweave.catalog;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A published, version-pinned extension. No expression language or system-role substitutions. */
public record StudioSpec(
        JsonNode input,
        JsonNode output,
        @Size(max = 4000) String template,
        @Size(max = 6) List<@NotNull @Valid Route> skills,
        @Min(1) @Max(8192) Integer perSkillTokens,
        @Min(1) @Max(16384) Integer totalSkillTokens,
        @Valid DiscoveryPlan discovery,
        @Valid Delegate delegate,
        Boolean compactSkills,
        @Valid Learning learning) {
    public record Learning(
            @Min(2) @Max(100) int minRuns,
            @Min(2) @Max(400) int minCalls,
            @Min(4) @Max(12) Integer minCases,
            @Min(60) @Max(100) Integer minPercent,
            @Min(2) @Max(4) Integer reviewers) {
        public Learning {
            if (minCases == null) minCases = 4;
            if (minPercent == null) minPercent = 90;
            if (reviewers == null) reviewers = 2;
        }
    }

    public StudioSpec(
            JsonNode input,
            JsonNode output,
            String template,
            List<Route> skills,
            Integer perSkillTokens,
            Integer totalSkillTokens) {
        this(
                input,
                output,
                template,
                skills,
                perSkillTokens,
                totalSkillTokens,
                null,
                null,
                null,
                null);
    }

    private static final Pattern VAR =
            Pattern.compile("\\{\\{(message|input\\.[A-Za-z][A-Za-z0-9_]{0,47})}}");

    public record Route(
            @NotBlank
                    @jakarta.validation.constraints.Pattern(
                            regexp = "[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}")
                    String ref,
            @Size(max = 12) List<@NotBlank @Size(max = 64) String> any) {
        public Route {
            any = any == null ? List.of() : List.copyOf(any);
        }

        public boolean matches(String text) {
            String value = text.toLowerCase(Locale.ROOT);
            return any.isEmpty()
                    || any.stream()
                            .anyMatch(k -> value.contains(k.strip().toLowerCase(Locale.ROOT)));
        }
    }

    public StudioSpec {
        input = copy(input);
        output = copy(output);
        skills = skills == null ? List.of() : List.copyOf(skills);
        template = template == null ? "" : template.strip();
    }

    private static JsonNode copy(JsonNode n) {
        return n == null || n.isNull() ? null : n.deepCopy();
    }

    @Override
    public JsonNode input() {
        return copy(input);
    }

    @Override
    public JsonNode output() {
        return copy(output);
    }

    public boolean structured() {
        return output != null;
    }

    public void check(AgentSpec spec) {
        if (discovery != null) discovery.check(spec);
        if (delegate != null) delegate.check(spec);
        if (Boolean.TRUE.equals(compactSkills) && skills.isEmpty())
            throw Fault.invalid("精简需要绑定组合技能");
        if (learning != null && (!spec.usesTools() || spec.tools().isEmpty() || delegate != null))
            throw Fault.invalid("经验学习仅适用于不含委托的工具应用");
        if (input != null) {
            ContractSchema.check(input);
            if (!ContractSchema.names(input).equals(new HashSet<>(spec.inputNames())))
                throw Fault.invalid("输入契约必须与业务参数名一致");
        }
        if (output != null) ContractSchema.check(output);
        if (!template.isEmpty()) {
            var m = VAR.matcher(template);
            int messages = 0;
            while (m.find()) {
                String key = m.group(1);
                if (key.equals("message")) messages++;
                else if (!spec.inputNames().contains(key.substring(6)))
                    throw Fault.invalid("提示模板引用了未声明的参数");
            }
            String rest = m.replaceAll("");
            if (messages != 1 || rest.contains("{{") || rest.contains("}}"))
                throw Fault.invalid("模板必须包含一个 {{message}}，仅允许 {{input.参数名}} 变量");
        }
        var keys = new HashSet<String>();
        for (var route : skills)
            if (!keys.add(route.ref().split("@")[0])) throw Fault.invalid("同一技能只可绑定一个版本");
        if (!skills.isEmpty() && (spec.skillRef() != null || !spec.skill().isEmpty()))
            throw Fault.invalid("多技能路由与单技能、内联规范互斥");
        if (!skills.isEmpty()
                && !spec.requiredTools().isEmpty()
                && skills.stream().noneMatch(r -> r.any().isEmpty()))
            throw Fault.invalid("必调工具须有常驻技能覆盖");
    }

    public String render(String message, Map<String, String> values) {
        if (template.isEmpty()) return message;
        return VAR.matcher(template)
                .replaceAll(
                        m -> {
                            var key = m.group(1);
                            if (key.equals("message")) return Matcher.quoteReplacement(message);
                            String value = values == null ? null : values.get(key.substring(6));
                            if (value == null) throw Fault.invalid("模板缺少参数 " + key);
                            return Matcher.quoteReplacement(value);
                        });
    }

    public void validate(String message, Map<String, String> values) {
        if (input != null) ContractSchema.arguments(input, values, false);
        if (render(message, values).length() > 24000) throw Fault.invalid("模板展开后超出字符预算");
    }

    public void verify(String answer) {
        if (output == null) return;
        try {
            ContractSchema.validate(output, ContractSchema.parse(answer), "answer");
        } catch (Fault failure) {
            throw new Fault(422, "OUTPUT_CONTRACT", "回答不符合已发布 JSON 契约，已拦截");
        }
    }
}
