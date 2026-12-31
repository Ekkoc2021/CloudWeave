package io.cloudweave.tool;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.catalog.Catalog;
import io.cloudweave.governance.ProjectRules;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Caller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** An owner cannot accidentally leave a publishable draft behind when a policy write fails. */
@RestController
class ConfiguredDraftApi {
    record Change(
            @PositiveOrZero long expectedRevision,
            @Valid @NotNull AgentSpec spec,
            @Valid @NotNull Invocation.Change policy) {}

    record Saved(Catalog.Draft draft, Invocation.Settings policy) {}

    private final Catalog catalog;
    private final ProjectRules project;
    private final ToolApprovals approvals;

    ConfiguredDraftApi(Catalog catalog, ProjectRules project, ToolApprovals approvals) {
        this.catalog = catalog;
        this.project = project;
        this.approvals = approvals;
    }

    @Transactional
    @PutMapping("/admin/agents/{key}/configured-draft")
    public Saved save(@Caller Actor actor, @PathVariable String key, @Valid @RequestBody Change change) {
        actor.own();
        // Keep the same lock order as admission, approval and deployment.
        project.lock(actor.project());
        var draft = catalog.save(actor, key, change.expectedRevision(), change.spec());
        return new Saved(draft, approvals.save(actor, key, change.policy()));
    }
}
