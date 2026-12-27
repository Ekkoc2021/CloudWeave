package io.cloudweave.tool;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.catalog.ToolInputContract;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.Execution;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Function;

@Component
public class ToolCatalog implements ToolInputContract {

    private final McpSettings settings;
    private final Json json;
    private final ReadOnlyMcp remote;

    ToolCatalog(McpSettings settings, Json json, ReadOnlyMcp remote) {
        this.json = json;
        this.settings = settings;
        this.remote = remote;
        var seen = new HashSet<String>();
        for (var b : settings.tools()) {
            Json.key(b.project());
            if (!Json.key(b.name()).matches("[a-z][a-z0-9_-]*")
                    || Set.of("load_skill", "current_date").contains(b.name())
                    || !seen.add(b.project() + "/" + b.name())) throw Fault.invalid("工具名称无效、保留或重复");
            if (b.parameter() == null
                    || !b.parameter().matches("[A-Za-z][A-Za-z0-9_]{0,47}")
                    || b.description() == null
                    || b.description().isBlank()) throw Fault.invalid("工具需要参数名和用途说明");
            ReadOnlyMcp.endpoint(b.endpoint());
        }
    }

    public List<String> allowed(Actor actor) {
        var names = new ArrayList<String>();
        names.add("current_date");
        for (var item : settings.tools())
            if (item.project().equals(actor.project())) names.add(item.name());
        return names;
    }

    @Override
    public List<String> requiredInputs(Actor actor, List<String> requiredTools) {
        if (requiredTools.isEmpty()) return List.of();
        return settings.tools().stream()
                .filter(
                        t ->
                                actor.project().equals(t.project())
                                        && requiredTools.contains(t.name()))
                .map(McpSettings.Binding::parameter)
                .distinct()
                .sorted()
                .toList();
    }

    @Override
    public void validateInputs(Actor actor, AgentSpec spec, Map<String, String> inputs) {
        if (!spec.usesTools()) return;
        // Bindings can be removed or changed after publication. Check again before admitting a run.
        validate(actor, spec);
        for (String name : requiredInputs(actor, spec.requiredTools())) {
            String value = inputs == null ? null : inputs.get(name);
            if (!Rights.validValue(value))
                throw Fault.invalid("必调工具参数 " + name + " 需填写 1–128 位字母、数字、点、横线或下划线");
        }

        if (spec.requiredTools().contains("current_date") && !actor.canCall("current_date", null))
            throw Fault.forbidden();
        for (var b : settings.tools()) {
            if (b.project().equals(actor.project())
                    && spec.requiredTools().contains(b.name())
                    && !actor.canCall(b.name(), inputs.get(b.parameter()))) throw Fault.forbidden();
        }
    }

    void validate(Actor actor, AgentSpec spec) {
        if (!allowed(actor).containsAll(spec.tools())) throw Fault.forbidden();
        for (var b : settings.tools()) {
            if (b.project().equals(actor.project())
                    && spec.tools().contains(b.name())
                    && !spec.inputNames().contains(b.parameter()))
                throw Fault.invalid("请声明工具所需参数 " + b.parameter());
        }
    }

    public List<ToolCallback> bind(Execution e) {
        var result = new ArrayList<ToolCallback>();
        if (e.spec.tools().contains("current_date") && e.actor.canCall("current_date", null))
            result.add(
                    callback(
                            "current_date",
                            "读取上海时区当前日期，仅在需要当日日期时调用。",
                            null,
                            ignore -> LocalDate.now(ZoneId.of("Asia/Shanghai")).toString()));
        if (!e.spec.skill().isBlank())
            result.add(
                    callback(
                            "load_skill",
                            "读取该应用批准的业务处理步骤，处理业务问题前使用。",
                            null,
                            ignore -> e.spec.skill()));
        for (var b : settings.tools()) {
            if (!b.project().equals(e.actor.project())
                    || !e.spec.tools().contains(b.name())
                    || e.task.input().inputs() == null
                    || !e.actor.canCall(b.name(), e.task.input().inputs().get(b.parameter())))
                continue;
            result.add(
                    callback(
                            b.name(),
                            b.description(),
                            b.parameter(),
                            supplied -> {
                                var input = e.task.input().inputs();
                                if (input == null
                                        || !supplied.equals(input.get(b.parameter()))
                                        || !e.actor.canCall(b.name(), supplied))
                                    throw Fault.forbidden();
                                return remote.execute(b, supplied);
                            }));
        }
        return List.copyOf(result);
    }

    private ToolCallback callback(
            String name, String description, String arg, Function<String, String> handler) {
        var properties =
                arg == null ? Map.of() : Map.of(arg, Map.of("type", "string", "maxLength", 128));
        String schema =
                json.write(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                properties,
                                "additionalProperties",
                                false,
                                "required",
                                arg == null ? List.of() : List.of(arg)));
        ToolDefinition meta =
                ToolDefinition.builder()
                        .name(name)
                        .description(description)
                        .inputSchema(schema)
                        .build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return meta;
            }

            @Override
            public String call(String args) {
                try {
                    var node = json.mapper().readTree(args);
                    if (!node.isObject()
                            || node.size() != properties.size()
                            || (arg != null
                                    && (!node.path(arg).isTextual()
                                            || !Rights.validValue(node.get(arg).asText()))))
                        throw Fault.invalid("工具参数不匹配");
                    return handler.apply(arg == null ? "" : node.get(arg).asText());
                } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                    throw Fault.invalid("工具参数无法解析");
                }
            }
        };
    }
}
