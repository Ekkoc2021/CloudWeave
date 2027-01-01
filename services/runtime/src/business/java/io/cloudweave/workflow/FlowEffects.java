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
    private final FlowCatalogPort catalog;

    public FlowEffects(
            JdbcTemplate db, Audit audit, Guard guard, Identities access, TicketOutbox tickets,
            FlowCatalogPort catalog) {
        this.catalog = catalog;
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

    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(Actor reviewer, Row row, Node node, String content, String note) {
        var e = node.effect();
        if (e == null) return;
        if (note.isBlank()) throw Fault.invalid("执行受控动作必须填写审批意见");
        var requester = access.resolve(row.project(), row.client(), row.user(), row.until());
        // Re-resolve the pinned version under the fresh requester, never the reviewer.
        var authorized = catalog.resolve(requester, row.ref()).graph().index().get(row.cursor());
        if (!node.equals(authorized)) throw Fault.conflict("审批节点与授权版本不一致");
        var policy = guard.allow(row.project(), e.kind().name().toLowerCase(Locale.ROOT));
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
