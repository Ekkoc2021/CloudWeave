package io.cloudweave.catalog;

import io.cloudweave.identity.*;
import io.cloudweave.production.Guard;
import io.cloudweave.runtime.Run;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record StudioApi(Catalog catalog, Guard guard, Identities identities) {
    record Preview(@NotNull @Valid AgentSpec spec, @NotNull @Valid Run.Input sample) {}

    @PostMapping("/admin/agents/{key}/preflight")
    Map<String, ?> preview(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Preview preview) {
        a.manage();
        var spec = preview.spec();
        var input = preview.sample();
        catalog.preflight(a, key, spec, input);
        guard.check(a, input.message(), input.inputs());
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
                "requiredTools",
                spec.requiredTools(),
                "structured",
                spec.structured(),
                "mode",
                spec.mode());
    }
}
