package io.cloudweave.catalog;

import io.cloudweave.identity.*;
import io.cloudweave.production.GuardPort;
import io.cloudweave.runtime.Run;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record StudioApi(Catalog catalog, GuardPort guard, Identities identities) {
    record Preview(@NotNull @Valid AgentSpec spec, @NotNull @Valid Run.Input sample) {}

    record Contract(
            UUID releaseId,
            List<String> fields,
            com.fasterxml.jackson.databind.JsonNode input,
            com.fasterxml.jackson.databind.JsonNode output,
            ApiOutput.View apiOutput) {}

    @GetMapping("/v1/agents/{key}/contract")
    Contract contract(@Caller Actor actor, @PathVariable String key) {
        var release = catalog.availableVersion(actor, io.cloudweave.common.Json.key(key), null);
        var studio = release.spec().studio();
        identities.fresh(actor);
        return new Contract(
                release.id(),
                release.spec().inputNames(),
                studio == null ? null : studio.input(),
                studio == null ? null : studio.output(),
                release.spec().outputPolicy().forCaller(actor));
    }

    @PostMapping("/admin/agents/{key}/preflight")
    Map<String, ?> preview(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Preview preview) {
        a.edit(key);
        var spec = preview.spec();
        var input = preview.sample();
        catalog.preflight(a, key, spec, input);
        if (!a.admin()) {
            identities.fresh(a);
            return Map.of("scope", "STRUCTURE_ONLY", "mode", spec.mode());
        }
        guard.check(a, input.message(), input.inputs());
        if (spec.studio() != null && !spec.studio().template().isEmpty())
            guard.check(a, spec.studio().render(input.message(), input.inputs()), null);
        identities.fresh(a);
        var plan = spec.studio();
        return Map.of(
                "userMessage",
                plan == null ? input.message() : plan.render(input.message(), input.inputs()),
                "skills",
                plan == null
                        ? List.of()
                        : plan.skills().stream()
                                .filter(r -> r.matches(input.message()))
                                .map(StudioSpec.Route::ref)
                                .toList(),
                "semanticAtRuntime",
                spec.discovery() != null,
                "requiredTools",
                spec.requiredTools(),
                "structured",
                spec.structured(),
                "mode",
                spec.mode());
    }
}
