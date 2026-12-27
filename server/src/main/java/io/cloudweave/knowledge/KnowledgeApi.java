package io.cloudweave.knowledge;

import io.cloudweave.identity.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
class KnowledgeApi {
    private final Knowledge kb;
    private final io.cloudweave.production.Guard guard;
    private final RetrievalEngine engine;

    private final io.cloudweave.governance.Admission admission;

    KnowledgeApi(
            Knowledge kb,
            RetrievalEngine engine,
            io.cloudweave.governance.Admission admission,
            io.cloudweave.production.Guard guard) {
        this.guard = guard;
        this.admission = admission;
        this.engine = engine;
        this.kb = kb;
    }

    record Import(
            @NotBlank @Size(max = 140) String title,
            @NotBlank @Size(max = 16000) String text,
            String embeddingRef,
            Integer chunkSize,
            Integer overlap) {}

    record Query(
            @NotBlank @Size(max = 4000) String query,
            @Min(1) @Max(20) Integer topK,
            @Size(max = 86) String retrievalRef) {}

    @GetMapping("/admin/knowledge-bases")
    java.util.List<Knowledge.Index> indexes(@Caller Actor actor) {
        return kb.list(actor);
    }

    @PutMapping("/admin/knowledge-bases/{name}/documents/{key}")
    Knowledge.Indexed ingest(
            @Caller Actor actor,
            @PathVariable String name,
            @PathVariable String key,
            @Valid @RequestBody Import body) {
        return kb.ingest(
                actor,
                name,
                key,
                body.title(),
                body.text(),
                body.embeddingRef(),
                body.chunkSize() == null ? 850 : body.chunkSize(),
                body.overlap() == null ? 0 : body.overlap());
    }

    @PostMapping("/v1/knowledge-bases/{name}/search")
    RetrievalEngine.Page search(
            @Caller Actor actor, @PathVariable String name, @Valid @RequestBody Query body) {
        if (actor.channel() == MemberProfile.Channel.DELEGATED)
            throw io.cloudweave.common.Fault.forbidden();
        if (!actor.canRead(name)) throw io.cloudweave.common.Fault.missing();
        guard.check(actor, body.query(), null);
        UUID lease;
        try {
            lease = admission.search(actor);
        } catch (io.cloudweave.common.Fault f) {
            admission.denied(actor, "SEARCH", f);
            throw f;
        }
        try {
            return engine.search(
                    actor,
                    name,
                    body.retrievalRef(),
                    body.query(),
                    body.topK() == null ? 5 : body.topK(),
                    false,
                    ignored -> {},
                    null);
        } finally {
            admission.release(lease);
        }
    }

    @GetMapping("/v1/sources/{id}")
    Knowledge.Source source(@Caller Actor actor, @PathVariable UUID id) {
        return kb.citedSource(actor, id);
    }
}
