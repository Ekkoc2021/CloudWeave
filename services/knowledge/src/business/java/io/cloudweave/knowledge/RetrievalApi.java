package io.cloudweave.knowledge;

import io.cloudweave.identity.*;
import io.cloudweave.registry.RegistryPort;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/admin/retrieval")
record RetrievalApi(
        RegistryPort registry, Reranker ranker, Knowledge knowledge, Identities identities) {
    @GetMapping
    List<RegistryPort.Item<RetrievalProfile>> list(@Caller Actor a) {
        return registry.list(a, RegistryPort.Kind.RETRIEVAL, RetrievalProfile.class);
    }

    @PutMapping("/{key}")
    RegistryPort.Item<RetrievalProfile> save(
            @Caller Actor a,
            @PathVariable String key,
            @Valid @RequestBody RegistryPort.Change<RetrievalProfile> change) {
        a.manage();
        var profile = change.config();
        profile.check();
        if (change.enabled()) {
            if (profile.mode() == RetrievalProfile.Mode.RERANK) ranker.check(a.project());
            if (!profile.additionalBases().isEmpty())
                knowledge.indexes(a, profile.additionalBases());
        }
        identities.fresh(a);
        return registry.save(a, RegistryPort.Kind.RETRIEVAL, key, change, RetrievalProfile.class);
    }
}
