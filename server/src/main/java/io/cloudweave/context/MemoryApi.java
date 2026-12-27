package io.cloudweave.context;

import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;
import io.cloudweave.runtime.RunStore;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record MemoryApi(
        Registry registry,
        VikingClient viking,
        Identities identities,
        RunStore runs,
        SessionMemory memory) {
    @GetMapping("/admin/memory")
    List<Registry.Item<MemoryProfile>> list(@Caller Actor a) {
        return registry.list(a, Registry.Kind.MEMORY, MemoryProfile.class);
    }

    @PutMapping("/admin/memory/{key}")
    Registry.Item<MemoryProfile> save(
            @Caller Actor a,
            @PathVariable String key,
            @Valid @RequestBody Registry.Change<MemoryProfile> change) {
        a.manage();
        change.config().check();
        if (change.enabled() && change.config().mode() == MemoryProfile.Mode.SHADOW)
            viking.check(a.project());
        identities.fresh(a);
        return registry.save(a, Registry.Kind.MEMORY, key, change, MemoryProfile.class);
    }

    @GetMapping("/v1/runs/{id}/context")
    Map<String, Object> trace(@Caller Actor a, @PathVariable UUID id) {
        runs.require(a, id);
        return memory.trace(a, id);
    }

    @DeleteMapping("/v1/conversations/{id}/memory")
    SessionMemory.Erasure erase(
            @Caller Actor a, @PathVariable UUID id, @RequestParam UUID releaseId) {
        return memory.erase(a, id, releaseId);
    }
}
