package io.cloudweave.tool;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.*;
import io.cloudweave.runtime.Execution;
import io.cloudweave.skill.*;
import io.cloudweave.tool.McpContracts.Target;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;

@Component
public class ToolCatalog implements ToolInputContract {
    private final McpSettings settings;
    private final Json json;
    private final ToolCallbacks callbacks;
    private final ToolDispatch remote;

    public interface InvocationPort {
        String invoke(UUID run, String name, com.fasterxml.jackson.databind.JsonNode args);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private InvocationPort transport;

    private String invoke(UUID run, Target target, Object value, Runnable check) {
        var args = value instanceof com.fasterxml.jackson.databind.JsonNode node ? node
                : json.mapper().createObjectNode().put(target.binding().parameter(), (String) value);
        if (transport == null) return remote.execute(run, target, args, check);
        check.run();
        return transport.invoke(run, target.binding().name(), args);
    }

    private final McpDirectory directory;
    private final SkillLibrary skills;
    private final Identities identities;
    private final Guard guard;
    private final org.springframework.beans.factory.ObjectProvider<io.cloudweave.runtime.RunStore>
            runs;

    ToolCatalog(
            McpSettings settings,
            Json json,
            ToolDispatch remote,
            McpDirectory directory,
            SkillLibrary skills,
            Identities identities,
            Guard guard,
            org.springframework.beans.factory.ObjectProvider<io.cloudweave.runtime.RunStore> runs) {
        this.runs = runs;
        this.guard = guard;
        this.settings = settings;
        this.json = json;
        this.callbacks = new ToolCallbacks(json);
        this.remote = remote;
        this.directory = directory;
        this.skills = skills;
        this.identities = identities;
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
        missing.removeAll(BoxGateway.NAMES);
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
        names.addAll(BoxGateway.NAMES.stream().sorted().toList());
        names.addAll(parameters(a).keySet().stream().sorted().toList());
        return names;
    }

    public interface Directory {
        Map<String, String> parameters(Actor actor);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private Directory lookup;

    @Override
    public Map<String, String> parameters(Actor a) {
        if (lookup != null) return lookup.parameters(a);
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
        if (spec.discovery() != null) skills.router().validate(a, spec.discovery());
        if (spec.routed() || spec.skillRef() != null || !spec.skill().isBlank())
            skills.resolve(a, key, spec);
        if (spec.usesTools()) {
            validate(a, spec);
            var policy = guard.current(a.project()).config();
            for (String name : spec.requiredTools()) {
                policy.allow(name);
                if (BoxGateway.NAMES.contains(name) && !a.canCall(name, key))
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
        allowed.addAll(BoxGateway.NAMES);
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

    /**
     * Never offer a model a schema outside the intersection of application, skill and object
     * grants.
     */
    public List<ToolCallback> bind(Execution e) {
        var skill = e.skill();
        if (skill != null
                && skill.loading() == SkillProfile.Loading.ON_DEMAND
                && !e.completed("load_skill"))
            return List.of(
                    callbacks.create(
                            "load_skill",
                            "读取技能操作步骤：" + skill.summary(),
                            null,
                            ignore -> skill.instructions()));
        var visible = skill == null ? e.spec.tools() : skill.tools();
        var choices = new ArrayList<ToolCallback>();
        var policy = guard.current(e.actor.project()).config();
        visible = visible.stream().filter(n -> !policy.deniedTools().contains(n)).toList();
        for (var name : visible)
            if (BoxGateway.NAMES.contains(name)
                    && policy.isolatedTools()
                    && e.actor.canCall(name, e.task.run().agentKey()))
                choices.add(
                        callbacks.create(
                                name,
                                name.equals("isolate_unique")
                                        ? "对本轮输入按行去重并保留顺序，不接受参数"
                                        : "统计本轮非空行数、唯一行与重复行数，不接受参数",
                                null,
                                ignore -> guard.execute(e, name)));
        var delegate = e.spec.delegate();
        if (delegate != null && visible.contains(Delegate.TOOL) && e.actor.canUse(delegate.agent()))
            choices.add(
                    callbacks.create(
                            Delegate.TOOL,
                            delegate.purpose() + "。异步提交当前问题，仅返回任务回执，禁止声称已完成。",
                            null,
                            ignore -> {
                                var child = runs.getObject().dispatch(e);
                                return json.write(
                                        Map.of(
                                                "state",
                                                "SUBMITTED",
                                                "runId",
                                                child.runId(),
                                                "agentKey",
                                                child.agentKey()));
                            }));
        if (visible.contains("current_date") && e.actor.canCall("current_date", null))
            choices.add(
                    callbacks.create(
                            "current_date",
                            "读取上海时区当前日期，仅在需要当日日期时调用。",
                            null,
                            ignore -> LocalDate.now(ZoneId.of("Asia/Shanghai")).toString()));
        if (!e.spec.skill().isBlank())
            choices.add(
                    callbacks.create(
                            "load_skill",
                            "读取该应用批准的业务处理步骤，处理业务问题前使用。",
                            null,
                            ignore -> e.spec.skill()));
        var inputs = e.task.input().inputs();
        for (var target : targets(e.actor, visible)) {
            var b = target.binding();
            var value = inputs == null ? null : inputs.get(b.parameter());
            if (!Rights.validValue(value) || !e.actor.canCall(b.name(), value)) continue;
            if (target.schema() != null) {
                com.fasterxml.jackson.databind.JsonNode expected;
                try {
                    expected = ContractSchema.arguments(target.schema(), inputs, true);
                } catch (Fault bad) {
                    if (e.spec.requiredTools().contains(b.name())) throw bad;
                    continue;
                }
                if (!JointAccess.allows(e.actor, b.name(), target.contract(), expected)) continue;
                choices.add(
                        callbacks.bound(
                                target,
                                expected,
                                args ->
                                        invoke(
                                                e.task.run().runId(),
                                                target,
                                                args,
                                                () -> {
                                                    identities.fresh(e.actor);
                                                    verify(
                                                            e.actor,
                                                            e.task.run().agentKey(),
                                                            e.spec);
                                                    if (!e.actor.canCall(b.name(), value)
                                                            || !JointAccess.allows(
                                                                    e.actor,
                                                                    b.name(),
                                                                    target.contract(),
                                                                    expected))
                                                        throw Fault.forbidden();
                                                    guard.before(e, b.name());
                                                })));
                continue;
            }
            choices.add(
                    callbacks.create(
                            b.name(),
                            b.description(),
                            b.parameter(),
                            supplied -> {
                                if (!supplied.equals(value) || !e.actor.canCall(b.name(), supplied))
                                    throw Fault.forbidden();
                                return invoke(
                                        e.task.run().runId(),
                                        target,
                                        supplied,
                                        () -> {
                                            identities.fresh(e.actor);
                                            verify(e.actor, e.task.run().agentKey(), e.spec);
                                            guard.before(e, b.name());
                                        });
                            }));
        }
        boolean semantic =
                e.spec.discovery() != null
                        && e.spec.discovery().tools() != DiscoveryPlan.Match.KEYWORD;
        if ((!semantic && (skill == null || !skill.search())) || choices.isEmpty())
            return List.copyOf(choices);
        if (!e.completed("search_tools"))
            return List.of(
                    callbacks.create(
                            "search_tools",
                            semantic
                                    ? "按用途检索本轮可用工具，query 只描述意图，不含业务编号。"
                                    : "按名称或用途关键词查找本轮可用工具，query 填一个关键词。",
                            "query",
                            query -> search(e, choices, query)));
        return choices.stream().filter(cb -> e.visible(cb.getToolDefinition().name())).toList();
    }

    private String search(Execution e, List<ToolCallback> choices, String query) {
        var candidates = new ArrayList<SemanticRouter.Candidate>();
        var descriptions = new LinkedHashMap<String, String>();
        String term = query.strip().toLowerCase(Locale.ROOT);
        for (var cb : choices) {
            var meta = cb.getToolDefinition();
            String text = meta.name() + " " + meta.description();
            candidates.add(
                    new SemanticRouter.Candidate(
                            meta.name(), text, text.toLowerCase(Locale.ROOT).contains(term)));
            descriptions.put(meta.name(), meta.description());
        }
        var matches = new LinkedHashMap<String, String>();
        for (String id : skills.router().select(e, false, query, candidates))
            matches.put(id, descriptions.get(id));
        if (e.spec.discovery() != null)
            e.diagnostic("search", Map.of("names", List.copyOf(matches.keySet())));
        e.discovered(matches.keySet());
        return matches.isEmpty() ? "没有匹配的可用工具。不得猜测工具名或编造结果。" : json.write(matches);
    }
}
