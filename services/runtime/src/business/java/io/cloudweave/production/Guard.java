package io.cloudweave.production;

import io.cloudweave.common.*;
import io.cloudweave.governance.ProjectRulesPort;
import io.cloudweave.identity.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.runtime.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.OPERATIONS)
public class Guard implements GuardPort {

    private final JdbcTemplate db;
    private final Json json;
    private final RegistryPort registry;
    private final ProjectRulesPort rules;
    private final Identities identities;
    private final BoxGateway box;
    private final Audit audit;

    public Guard(
            JdbcTemplate db,
            Json json,
            RegistryPort registry,
            ProjectRulesPort rules,
            Identities identities,
            BoxGateway box,
            Audit audit) {
        this.db = db;
        this.json = json;
        this.registry = registry;
        this.rules = rules;
        this.identities = identities;
        this.box = box;
        this.audit = audit;
    }

    public Version current(String project) {
        var head = registry.head(project, RegistryPort.Kind.GUARD, GuardPolicy.class);
        return new Version(head == null ? 0 : head.revision(),
                head == null ? GuardRules.DEFAULTS : head.config(), box.registered(project));
    }

    @Override
    public ToolLimits tools(String project) {
        var version = current(project);
        var policy = version.config();
        return new ToolLimits(version.revision(), new GuardRules(policy).disabled(),
                policy.approvalSeconds(), policy.retentionMinutes());
    }

    public GuardPolicy allow(String project, String name) {
        var policy = current(project).config();
        new GuardRules(policy).allow(name);
        return policy;
    }

    @Transactional
    public Version save(Actor a, RegistryPort.Change<GuardPolicy> c) {
        a.own();
        new GuardRules(c.config()).validate();
        if (!c.enabled() || c.config().isolatedTools() && !box.registered(a.project()))
            throw Fault.invalid("策略须启用，隔离工具须先由部署方登记");
        rules.lock(a.project());
        identities.fresh(a);
        registry.save(a, RegistryPort.Kind.GUARD, "project", c, GuardPolicy.class);
        return current(a.project());
    }

    @Override
    public void preview(Actor owner, long revision, String text, Map<String, String> fields) {
        owner.own();
        var version = current(owner.project());
        if (version.revision() != revision) throw Fault.conflict("项目安全策略已变化，请重新预演");
        new GuardRules(version.config()).input(text, fields);
    }

    @Override
    public void check(Actor a, String text, Map<String, String> fields) {
        if (new GuardRules(current(a.project()).config()).input(text, fields))
            audit.record(a, "guard.signal", "INSTRUCTION");
    }

    public GuardPolicy before(Execution e, String name) {
        identities.fresh(e.actor);
        e.checkActive();
        if (!Boolean.TRUE.equals(
                db.queryForObject(
                        "select exists(select from cw_run where id=? and status='running' and"
                                + " due_at>clock_timestamp() and cw_flow_active(flow_id))",
                        Boolean.class,
                        e.task.run().runId()))) throw Fault.conflict("任务已停止");
        return allow(e.actor.project(), name);
    }

    public String execute(Execution e, String name) {
        before(e, name);
        if (!e.actor.canCall(name, e.task.run().agentKey())) throw Fault.forbidden();
        return box.execute(e.actor.project(), name, e.task.input().message());
    }

    // The remote protocol cap is independent and may be lower. Never externalize skill
    // instructions.
    @Transactional
    public String output(Execution e, String name, String text) {
        var policy = before(e, name);
        if (Set.of("load_skill", "search_tools").contains(name))
            return text; // Keep control messages intact.
        if (new GuardRules(policy).inspect(text) != null) audit.record(e.actor, "guard.tool_signal", name);
        if (text.length() <= policy.overflowChars()) return text;
        var id = UUID.randomUUID();
        int inserted =
                db.update(
                        """
insert into cw_tool_result(id,run_id,name,body,expires)
select ?,id,?,?,clock_timestamp()+?*interval '1 minute' from cw_run
where id=? and status='running' and forgotten_at is null and cw_flow_active(flow_id) for update
""",
                        id,
                        name,
                        text,
                        policy.retentionMinutes(),
                        e.task.run().runId());
        if (inserted != 1) throw Fault.conflict("运行已停止");
        int end = policy.summaryChars();
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "\n[结果节选，禁止据此推断全文，结果编号 " + id + "]";
    }

    @Scheduled(fixedDelay = 60000)
    public void purge() {
        db.update(
                "delete from cw_tool_result where id in (select id from cw_tool_result where"
                        + " expires<=clock_timestamp() limit 256 for update skip locked)");
        db.update(
                "update cw_flow_effect set body=null where (flow_id,node) in (select flow_id,node"
                    + " from cw_flow_effect where body is not null and expires<=clock_timestamp()"
                    + " limit 256 for update skip locked)");
    }
}
