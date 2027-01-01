package io.cloudweave.tool;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.*;
import io.cloudweave.runtime.Execution;
import io.cloudweave.skill.*;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;

@Component
record ToolRuntime(
        Json json,
        ToolInputContract catalog,
        ToolInvocation invocation,
        SkillLibrary skills,
        Identities identities,
        Guard guard,
        org.springframework.beans.factory.ObjectProvider<io.cloudweave.runtime.RunStore> runs) {

    void validate(Actor actor, AgentSpec spec) {
        catalog.validateDefinition(actor, spec);
    }

    void verify(Actor actor, String key, AgentSpec spec) {
        catalog.verify(actor, key, spec);
    }

    private String dispatch(Execution execution, ToolInputContract.Offer offer) {
        identities.fresh(execution.actor);
        verify(execution.actor, execution.task.run().agentKey(), execution.spec);
        guard.before(execution, offer.name());
        return invocation.invoke(execution.task.run().runId(), offer.name(), offer.arguments());
    }

    /**
     * Never offer a model a schema outside the intersection of application, skill and object
     * grants.
     */
    public List<ToolCallback> bind(Execution e) {
        var callbacks = new ToolCallbacks(json);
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
            if (GuardPolicy.BOX_NAMES.contains(name)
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
        for (var offer : catalog.offers(e.actor, e.spec, inputs, List.copyOf(visible))) {
            if (offer.schema() != null) {
                choices.add(callbacks.bound(offer, offer.arguments(), args -> dispatch(e, offer)));
            } else {
                choices.add(callbacks.create(offer.name(), offer.description(), offer.parameter(), supplied -> {
                    if (!supplied.equals(offer.arguments().path(offer.parameter()).asText())) throw Fault.forbidden();
                    return dispatch(e, offer);
                }));
            }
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
