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
