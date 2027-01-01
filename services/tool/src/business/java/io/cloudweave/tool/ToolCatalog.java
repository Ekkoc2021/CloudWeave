package io.cloudweave.tool;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.*;
import io.cloudweave.tool.McpContracts.Target;

import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class ToolCatalog implements ToolInputContract {
    private final McpSettings settings;
    private final Json json;
    private final McpDirectory directory;
    private final SkillValidation skills;
    private final GuardPort guard;

    ToolCatalog(McpSettings settings, Json json, McpDirectory directory,
            SkillValidation skills, GuardPort guard) {
        this.guard = guard;
        this.settings = settings;
        this.json = json;
        this.directory = directory;
        this.skills = skills;
        var seen = new HashSet<String>();
        for (var b : settings.tools()) {
            Json.key(b.project());
            if (!Json.key(b.name()).matches("[a-z][a-z0-9_-]*")
                    || McpDirectory.reserved(b.name())
                    || !seen.add(b.project() + "/" + b.name())) throw Fault.invalid("工具名称无效、保留或重复");
            if (b.parameter() == null
                    || !b.parameter().matches("[A-Za-z][A-Za-z0-9_]{0,47}")
                    || b.description() == null
                    || b.description().isBlank()) throw Fault.invalid("工具需要参数名和用途说明");
            ReadOnlyMcp.endpoint(b.endpoint());
        }
    }

    /** Resolve just this release's tools. Static-only applications incur no registration SQL. */
    private List<Target> targets(Actor a, Collection<String> names) {
        var result = new ArrayList<Target>();
        var missing = new HashSet<>(names);
        missing.remove("current_date");
        missing.remove(Delegate.TOOL);
        missing.removeAll(GuardPolicy.BOX_NAMES);
        for (var b : settings.tools())
            if (b.project().equals(a.project()) && missing.remove(b.name()))
                result.add(Target.fixed(b));
        if (!missing.isEmpty()) result.addAll(directory.active(a, missing));
        return result;
    }

    public List<String> allowed(Actor a) {
        var names = new ArrayList<String>();
        names.add("current_date");
        names.add(Delegate.TOOL);
        names.addAll(GuardPolicy.BOX_NAMES.stream().sorted().toList());
        names.addAll(parameters(a).keySet().stream().sorted().toList());
        return names;
    }

    @Override
    public Map<String, String> parameters(Actor a) {
        return projectParameters(a.project());
    }

    // IAM validates grants before a project account exists. No endpoint or secret leaves Tool.
    Map<String, String> projectParameters(String project) {
        var fields = new HashMap<>(directory.parameters(project));
        for (var b : settings.tools())
            if (b.project().equals(project)) fields.put(b.name(), b.parameter());
        return Map.copyOf(fields);
    }

    @Override
    public void verify(Actor a, String key, AgentSpec spec) {
        verify(a, key, spec, spec.usesTools() ? guard.tools(a.project()) : null);
    }

    void verify(Actor a, String key, AgentSpec spec, GuardPort.ToolLimits limits) {
        if (spec.discovery() != null || spec.routed() || spec.skillRef() != null || !spec.skill().isBlank())
            skills.verify(a, key, spec);
        if (spec.usesTools()) {
            validate(a, spec);
            for (String name : spec.requiredTools()) {
                if (limits.disabled().contains(name)) throw Fault.forbidden();
                if (GuardPolicy.BOX_NAMES.contains(name) && !a.canCall(name, key))
                    throw Fault.forbidden();
            }
        }
    }

    @Override
    public void validateInputs(Actor actor, AgentSpec spec, Map<String, String> inputs) {
        if (!spec.usesTools()) return;
        for (var target : validate(actor, spec)) {
            var b = target.binding();
            if (!spec.requiredTools().contains(b.name())) continue;
            String value = inputs == null ? null : inputs.get(b.parameter());
            if (!Rights.validValue(value))
                throw Fault.invalid("必调工具参数 " + b.parameter() + " 需填写 1–128 位字母、数字、点、横线或下划线");
            if (!actor.canCall(b.name(), value)) throw Fault.forbidden();
            if (target.schema() != null
                    && !JointAccess.allows(
                            actor,
                            b.name(),
                            target.contract(),
                            ContractSchema.arguments(target.schema(), inputs, true)))
                throw Fault.forbidden();
        }
        if (spec.requiredTools().contains(Delegate.TOOL) && !actor.canUse(spec.delegate().agent()))
            throw Fault.forbidden();
        if (spec.requiredTools().contains("current_date") && !actor.canCall("current_date", null))
            throw Fault.forbidden();
    }

    List<Target> validate(Actor actor, AgentSpec spec) {
        var targets = targets(actor, spec.tools());
        var allowed = new HashSet<String>();
        allowed.add("current_date");
        if (spec.delegate() != null) allowed.add(Delegate.TOOL);
        allowed.addAll(GuardPolicy.BOX_NAMES);
        for (var target : targets) {
            var b = target.binding();
            allowed.add(b.name());
            if (target.schema() != null) {
                ContractSchema.check(target.schema());
                for (var field : target.schema().path("required"))
                    if (!spec.inputNames().contains(field.asText()))
                        throw Fault.invalid("请声明必填工具参数 " + field.asText());
            }
            if (!spec.inputNames().contains(b.parameter()))
                throw Fault.invalid("请声明工具所需参数 " + b.parameter());
        }
        if (!allowed.containsAll(spec.tools())) throw Fault.forbidden();
        return targets;
    }

    @Override
    public void validateDefinition(Actor actor, AgentSpec spec) {
        validate(actor, spec);
    }

    @Override
    public List<Offer> offers(Actor actor, AgentSpec spec, Map<String, String> inputs, List<String> visible) {
        if (!spec.tools().containsAll(visible)) throw Fault.forbidden();
        var offers = new ArrayList<Offer>();
        for (var target : targets(actor, visible)) {
            var binding = target.binding();
            var value = inputs == null ? null : inputs.get(binding.parameter());
            if (!Rights.validValue(value) || !actor.canCall(binding.name(), value)) continue;
            try {
                var args = target.schema() == null
                        ? json.mapper().createObjectNode().put(binding.parameter(), value)
                        : ContractSchema.arguments(target.schema(), inputs, true);
                if (JointAccess.allows(actor, binding.name(), target.contract(), args))
                    offers.add(new Offer(binding.name(), binding.description(), binding.parameter(), target.schema(), args));
            } catch (Fault bad) {
                if (spec.requiredTools().contains(binding.name())) throw bad;
            }
        }
        return List.copyOf(offers);
    }
}
