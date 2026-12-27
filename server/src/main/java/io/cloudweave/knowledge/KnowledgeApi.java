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
            @NotBlank @Size(max = 140) String title, @NotBlank @Size(max = 16000) String text) {}

    record Query(@NotBlank @Size(max = 4000) String query, @Min(1) @Max(20) Integer topK) {}

    @PutMapping("/admin/knowledge-bases/{name}/documents/{key}")
    Knowledge.Indexed ingest(
            @Caller Actor actor,
            @PathVariable String name,
            @PathVariable String key,
            @Valid @RequestBody Import body) {
        return kb.ingest(actor, name, key, body.title(), body.text());
    }

    @PostMapping("/v1/knowledge-bases/{name}/search")
    Knowledge.Page search(
            @Caller Actor actor, @PathVariable String name, @Valid @RequestBody Query body) {
        return kb.search(actor, name, body.query(), body.topK() == null ? 5 : body.topK());
    }

    @GetMapping("/v1/sources/{id}")
    Knowledge.Source source(@Caller Actor actor, @PathVariable UUID id) {
        return kb.source(actor, id);
    }
}
