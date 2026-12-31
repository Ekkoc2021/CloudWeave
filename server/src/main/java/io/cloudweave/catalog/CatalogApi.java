package io.cloudweave.catalog;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
public class CatalogApi {
    private final Catalog catalog;

    public interface Gate {
        boolean prepare(Actor actor, String key, long revision, Long version);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private Gate gate;

    private final ReleasePolicy.Regression regression;

    CatalogApi(Catalog catalog, ReleasePolicy.Regression regression) {
        this.catalog = catalog;
        this.regression = regression;
    }

    record Change(@PositiveOrZero long expectedRevision, @NotNull @Valid AgentSpec spec) {}

    record Publish(
            @Positive long revision,
            @PositiveOrZero Long expectedDeploymentVersion,
            ReleasePolicy.Evidence evidence) {}

    record Rollback(
            @NotNull UUID releaseId, @NotNull @PositiveOrZero Long expectedDeploymentVersion) {}

    @GetMapping("/v1/me")
    Actor me(@Caller Actor actor) {
        return actor;
    }

    @GetMapping("/v1/agents")
    Map<String, Object> list(
            @Caller Actor actor,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "") String cursor) {
        if (limit < 1 || limit > 100) throw Fault.invalid("每页允许 1 至 100 个应用");
        if (!cursor.isEmpty()) io.cloudweave.common.Json.key(cursor);
        var page = catalog.visible(actor, cursor, limit + 1);
        if (page.size() <= limit) return Map.of("items", page);
        return Map.of(
                "items", page.subList(0, limit), "nextCursor", page.get(limit - 1).agentKey());
    }

    @GetMapping("/admin/agents")
    List<Catalog.Summary> drafts(@Caller Actor actor) {
        return catalog.drafts(actor);
    }

    @PutMapping("/admin/agents/{key}")
    Catalog.Draft save(
            @Caller Actor actor, @PathVariable String key, @Valid @RequestBody Change change) {
        return catalog.save(actor, key, change.expectedRevision(), change.spec());
    }

    @GetMapping("/admin/agents/{key}")
    Catalog.Draft draft(@Caller Actor actor, @PathVariable String key) {
        return catalog.draft(actor, key);
    }

    @PostMapping("/admin/agents/{key}/publish")
    Catalog.Release publish(
            @Caller Actor actor, @PathVariable String key, @Valid @RequestBody Publish request) {
        // The scheduling transaction must commit even though publication is deferred.
        if ((gate == null ? (Gate) regression::prepare : gate)
                .prepare(actor, key, request.revision(), request.expectedDeploymentVersion()))
            throw new Fault(409, "REGRESSION_PENDING", "已排队或正在回归，请在接入中心查看结果，通过后再发布");
        return catalog.publish(
                actor,
                key,
                request.revision(),
                request.expectedDeploymentVersion(),
                request.evidence());
    }

    @GetMapping("/admin/agents/{key}/releases")
    List<Catalog.Release> history(
            @Caller Actor actor,
            @PathVariable String key,
            @RequestParam(required = false) Long beforeRevision,
            @RequestParam(required = false) Integer limit) {
        // Keep the historical response shape for integrations that did not opt into paging.
        if (beforeRevision == null && limit == null) return catalog.history(actor, key);
        long before = beforeRevision == null ? Long.MAX_VALUE : beforeRevision;
        int size = limit == null ? 25 : limit;
        if (before <= 0 || size < 1 || size > 100) throw Fault.invalid("请核对历史修订号与分页大小");
        return catalog.history(actor, key, before, size);
    }

    @PostMapping("/admin/agents/{key}/rollback")
    Catalog.Draft rollback(
            @Caller Actor actor, @PathVariable String key, @Valid @RequestBody Rollback request) {
        return catalog.rollback(
                actor, key, request.releaseId(), request.expectedDeploymentVersion());
    }
}
