package io.cloudweave.knowledge;

import io.cloudweave.identity.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
class KnowledgeApi {
    private final Knowledge kb;

    KnowledgeApi(Knowledge kb) {
        this.kb = kb;
    }

    record Import(
            @NotBlank @Size(max = 140) String title,
            @NotBlank @Size(max = 16000) String text,
            String embeddingRef) {}

    record Query(@NotBlank @Size(max = 4000) String query, @Min(1) @Max(20) Integer topK) {}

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
        return kb.ingest(actor, name, key, body.title(), body.text(), body.embeddingRef());
    }

    @PostMapping("/v1/knowledge-bases/{name}/search")
    Knowledge.Page search(
            @Caller Actor actor, @PathVariable String name, @Valid @RequestBody Query body) {
        if (actor.channel() == MemberProfile.Channel.DELEGATED)
            throw io.cloudweave.common.Fault.forbidden();
        return kb.search(actor, name, body.query(), body.topK() == null ? 5 : body.topK());
    }

    @GetMapping("/v1/sources/{id}")
    Knowledge.Source source(@Caller Actor actor, @PathVariable UUID id) {
        return kb.citedSource(actor, id);
    }
}
