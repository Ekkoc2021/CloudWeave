package io.cloudweave.workflow;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.Guard;
import io.cloudweave.workflow.FlowDefinition.*;
import io.cloudweave.workflow.FlowStore.Row;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** Only local, transactional actions. Never turn model output into a target or a command. */
@Service
public class FlowEffects {
    private final JdbcTemplate db;
    private final Audit audit;
    private final Guard guard;
    private final Identities access;
    private final TicketOutbox tickets;

    public FlowEffects(
            JdbcTemplate db, Audit audit, Guard guard, Identities access, TicketOutbox tickets) {
        this.tickets = tickets;
        this.db = db;
        this.audit = audit;
        this.guard = guard;
        this.access = access;
    }

    static String instruction(Node node) {
        var effect = node.effect();
        if (effect == null) return node.text();
        if (effect.kind() == Operation.DISPATCH_TICKET)
            return "【批准后排队派发工单 "
                    + effect.target()
                    + " 版本 "
                    + effect.version()
                    + "，交付结果见工单台账】 "
                    + Objects.toString(node.text(), "");
        String prefix =
                effect.kind() == Operation.EXPORT_REPORT
                        ? "批准后将本次材料生成可下载副本"
                        : "批准后立即停用调度 " + effect.target() + " 版本 " + effect.version() + " 并清除其定时输入";
        return "【" + prefix + "】 " + Objects.toString(node.text(), "");
    }

    static void authorize(Actor actor, String key, Effect e) {
        if (e.kind() == Operation.DISPATCH_TICKET) {
            if (!actor.canCall("dispatch_ticket", e.target())) throw Fault.forbidden();
        } else if (e.kind() == Operation.PAUSE_SCHEDULE) actor.manage();
        else if (!actor.canCall("export_report", key)) throw Fault.forbidden();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(Actor reviewer, Row row, Node node, String content, String note) {
        var e = node.effect();
        if (e == null) return;
        if (note.isBlank()) throw Fault.invalid("执行受控动作必须填写审批意见");
        var requester = access.resolve(row.project(), row.client(), row.user(), row.until());
        authorize(requester, row.key(), e);
        var policy = guard.current(row.project()).config();
        policy.allow(e.kind().name().toLowerCase(Locale.ROOT));
        switch (e.kind()) {
            case DISPATCH_TICKET -> reviewer.own();
            case EXPORT_REPORT -> guard.check(requester, content, null);
            case PAUSE_SCHEDULE -> {
                reviewer.own();
                if (db.update(
                                """
update cw_flow_schedule set enabled=false,next_at=null,payload='{}',version=version+1
where project=? and job_key=? and enabled and version=?
""",
                                row.project(),
                                e.target(),
                                e.version())
                        != 1) throw Fault.conflict("目标任务不存在、已停用或版本已变化");
            }
        }
        db.update(
                """
insert into cw_flow_effect(flow_id,node,operation,target,revision,body,expires)
values(?,?,?,?,?,?,clock_timestamp()+?*interval '1 minute')
""",
                row.id(),
                node.id(),
                e.kind().name(),
                e.target(),
                e.version(),
                e.kind() == Operation.EXPORT_REPORT ? content : null,
                policy.retentionMinutes());
        if (e.kind() == Operation.DISPATCH_TICKET) tickets.enqueue(reviewer, row, node);
        audit.record(
                reviewer,
                "effect." + e.kind().name().toLowerCase(Locale.ROOT),
                row.id() + "/" + node.id());
    }
}

@RestController
class ReportApi {
    private final Workflows flows;
    private final JdbcTemplate db;
    private final Guard guard;
    private final Audit audit;

    ReportApi(Workflows flows, JdbcTemplate db, Guard guard, Audit audit) {
        this.flows = flows;
        this.db = db;
        this.guard = guard;
        this.audit = audit;
    }

    @GetMapping("/v1/workflow-runs/{id}/reports/{node}")
    @Transactional(readOnly = false, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> read(
            @Caller Actor a, @PathVariable UUID id, @PathVariable String node) {
        flows.read(a, id);
        guard.current(a.project()).config().allow("export_report");
        var item =
                db
                        .queryForList(
                                """
select e.body,e.created_at,e.expires from cw_flow_effect e join cw_flow w on e.flow_id=w.id
where w.id=? and w.project=? and node=? and operation='EXPORT_REPORT' and body is not null and expires>clock_timestamp()
and w.erased_at is null and cw_flow_visible(w.id)
""",
                                id,
                                a.project(),
                                Json.key(node))
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        audit.record(a, "report.read", id + "/" + node);
        return item;
    }
}
