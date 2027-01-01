package io.cloudweave.resilience;

import io.cloudweave.identity.*;
import io.cloudweave.model.*;
import io.cloudweave.registry.RegistryPort;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/admin/policies")
class PolicyApi {
    private final RegistryPort registry;
    private final ModelDirectory models;
    private final AttemptLog attempts;
    private final CircuitBreaker breakers;

    PolicyApi(
            RegistryPort registry, ModelDirectory models, AttemptLog attempts, CircuitBreaker breakers) {
        this.registry = registry;
        this.models = models;
        this.attempts = attempts;
        this.breakers = breakers;
    }

    @GetMapping
    List<RegistryPort.Item<ResiliencePolicy>> list(@Caller Actor a) {
        return registry.list(a, RegistryPort.Kind.POLICY, ResiliencePolicy.class);
    }

    @PutMapping("/{key}")
    RegistryPort.Item<ResiliencePolicy> save(
            @Caller Actor a,
            @PathVariable String key,
            @Valid @RequestBody RegistryPort.Change<ResiliencePolicy> change) {
        a.manage();
        var p = change.config();
        p.check();
        if (change.enabled())
            for (String ref : p.fallbacks()) models.target(a, ref, ModelProfile.Kind.CHAT);
        return registry.save(a, RegistryPort.Kind.POLICY, key, change, ResiliencePolicy.class);
    }

    @GetMapping("/attempts")
    List<AttemptLog.Entry> recent(@Caller Actor a, @RequestParam(required = false) UUID runId) {
        return attempts.recent(a, runId);
    }

    @GetMapping("/circuits")
    List<CircuitBreaker.State> circuits(@Caller Actor a) {
        a.manage();
        return breakers.list(a.project());
    }
}
