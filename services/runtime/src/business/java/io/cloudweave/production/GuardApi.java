package io.cloudweave.production;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.runtime.RunStore;

import jakarta.validation.Valid;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record GuardApi(Guard guard, RunStore runs, JdbcTemplate db, Audit audit) {
    @GetMapping("/admin/guard")
    Guard.Version policy(@Caller Actor a) {
        a.own();
        return guard.current(a.project());
    }

    @PutMapping("/admin/guard")
    Guard.Version save(@Caller Actor a, @Valid @RequestBody RegistryPort.Change<GuardPolicy> c) {
        return guard.save(a, c);
    }

    @GetMapping("/v1/runs/{id}/outputs")
    List<Map<String, Object>> outputs(@Caller Actor a, @PathVariable UUID id) {
        runs.requireDiagnostics(a, id);
        return db.queryForList(
                "select id,name,expires,length(body) chars from cw_tool_result where run_id=? and"
                        + " expires>clock_timestamp()",
                id);
    }

    @GetMapping("/v1/runs/{id}/outputs/{output}")
    Map<String, String> read(@Caller Actor a, @PathVariable UUID id, @PathVariable UUID output) {
        var run = runs.requireDiagnostics(a, id);
        var result =
                db
                        .query(
                                "select name,body from cw_tool_result where id=? and run_id=? and"
                                        + " expires>clock_timestamp()",
                                (r, i) -> Map.of("name", r.getString(1), "body", r.getString(2)),
                                output,
                                id)
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        guard.current(a.project()).config().allow(result.get("name"));
        if (GuardPolicy.BOX_NAMES.contains(result.get("name"))
                && !a.canCall(result.get("name"), run.agentKey())) throw Fault.forbidden();
        audit.record(a, "tool.output_read", output.toString());
        return result;
    }
}
