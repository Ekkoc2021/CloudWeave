package io.cloudweave.knowledge;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.*;

@RestController
@RequestMapping("/admin/knowledge-bases")
record DocumentApi(Knowledge knowledge, IngestQueue queue) {
    @GetMapping("/documents")
    List<Knowledge.Document> docs(@Caller Actor actor) {
        return knowledge.documents(actor);
    }

    @GetMapping("/jobs")
    List<IngestQueue.Job> jobs(@Caller Actor actor) {
        return queue.list(actor);
    }

    @DeleteMapping("/{kb}/documents/{key}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(
            @Caller Actor actor,
            @PathVariable String kb,
            @PathVariable String key,
            @RequestParam long revision) {
        knowledge.delete(actor, Json.key(kb), Json.key(key), revision);
    }

    private boolean pdf(MultipartFile file) {
        var name = Objects.toString(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
        if (name.endsWith(".pdf")) return true;
        if (!name.endsWith(".txt") && !name.endsWith(".md"))
            throw Fault.invalid("支持 PDF、TXT 和 Markdown 文件");
        return false;
    }

    @PostMapping("/preview")
    List<String> preview(
            @Caller Actor actor,
            @RequestParam MultipartFile file,
            @RequestParam int chunkSize,
            @RequestParam int overlap)
            throws IOException {
        actor.manage();
        return DocumentParser.parse(file.getBytes(), pdf(file), chunkSize, overlap);
    }

    @PostMapping("/{kb}/documents/{key}/jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    IngestQueue.Receipt enqueue(
            @Caller Actor actor,
            @PathVariable String kb,
            @PathVariable String key,
            @RequestParam MultipartFile file,
            @RequestParam String title,
            @RequestParam(required = false) String embeddingRef,
            @RequestParam int chunkSize,
            @RequestParam int overlap)
            throws IOException {
        actor.manage();
        return queue.enqueue(
                actor,
                kb,
                key,
                title,
                embeddingRef,
                chunkSize,
                overlap,
                pdf(file),
                file.getBytes());
    }
}
