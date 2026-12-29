package io.cloudweave.governance;

import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;
import io.cloudweave.runtime.RunStore;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.*;

@RestController
record GovernanceApi(
        ProjectRules rules,
        Registry registry,
        Operations ops,
        QuotaWindows windows,
        WindowAudit audit,
        RunStore runs,
        Identities identities) {
    @GetMapping("/admin/governance")
    ProjectRules.Version current(@Caller Actor a) {
        a.manage();
        return rules.current(a.project());
    }

    record Snapshot(long revision, QuotaWindows.Mode effective, WindowAudit.Result audit) {}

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
    List<Registry.Item<Quota>> versions(@Caller Actor a) {
        return registry.list(a, Registry.Kind.QUOTA, Quota.class);
    }

    @PutMapping("/admin/governance")
    ProjectRules.Version save(@Caller Actor a, @RequestBody @Valid Registry.Change<Quota> change) {
        return rules.update(a, change);
    }

    @GetMapping("/admin/governance/overview")
    Map<String, Object> overview(@Caller Actor a, @RequestParam(defaultValue = "5") int minutes) {
        a.manage();
        identities.fresh(a);
        return ops.overview(a.project(), minutes);
    }

    @GetMapping("/admin/governance/statement")
    Map<String, Object> bill(@Caller Actor a, @RequestParam LocalDate day) {
        a.manage();
        identities.fresh(a);
        return ops.statement(a.project(), day);
    }

    @GetMapping("/v1/runs/{id}/trace")
    Map<String, Object> trace(@Caller Actor a, @PathVariable UUID id) {
        runs.requireDiagnostics(a, id);
        var result = ops.trace(a.project(), id);
        runs.require(a, id);
        return result;
    }
}
