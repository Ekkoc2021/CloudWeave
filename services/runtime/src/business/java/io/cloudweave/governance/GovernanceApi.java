package io.cloudweave.governance;

import io.cloudweave.identity.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.runtime.RunStore;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.*;

@RestController
record GovernanceApi(
        ProjectRulesPort rules,
        RegistryPort registry,
        Operations ops,
        QuotaWindows windows,
        WindowAudit audit,
        RunStore runs,
        Identities identities) {
    @GetMapping("/admin/governance")
    ProjectRulesPort.Version current(@Caller Actor a) {
        a.manage();
        return rules.current(a.project());
    }

    record Snapshot(long revision, WindowMode effective, WindowAudit.Result audit) {}

    @GetMapping("/admin/governance/windows")
    Snapshot windows(@Caller Actor a) {
        a.manage();
        identities.fresh(a);
        var current = rules.current(a.project());
        return new Snapshot(
                current.revision(),
                windows.effective(current.config()),
                audit.inspect(a.project()));
    }

    @GetMapping("/admin/governance/versions")
    List<RegistryPort.Item<Quota>> versions(@Caller Actor a) {
        return registry.list(a, RegistryPort.Kind.QUOTA, Quota.class);
    }

    @PutMapping("/admin/governance")
    ProjectRulesPort.Version save(@Caller Actor a, @RequestBody @Valid RegistryPort.Change<Quota> change) {
        return rules.update(a, change);
    }

    @GetMapping("/admin/governance/overview")
    Map<String, Object> overview(@Caller Actor a, @RequestParam(defaultValue = "5") int minutes) {
        a.manage();
        identities.fresh(a);
        return ops.overview(a.project(), minutes);
    }

    @GetMapping("/v1/runs/{id}/trace")
    Map<String, Object> trace(@Caller Actor a, @PathVariable UUID id) {
        runs.requireDiagnostics(a, id);
        var result = ops.trace(a.project(), id);
        runs.require(a, id);
        return result;
    }
}
