package io.cloudweave.tool;

import io.cloudweave.tool.ApprovalPolicy.*;

import static io.cloudweave.tool.Invocation.*;

import io.cloudweave.identity.*;
import io.cloudweave.runtime.Run;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record ToolApprovalApi(ToolApprovals approvals) {
    @GetMapping("/admin/agents/{key}/tool-policy")
    Settings settings(@Caller Actor actor, @PathVariable String key) {
        return approvals.settings(actor, key);
    }

    @PutMapping("/admin/agents/{key}/tool-policy")
    Settings save(
            @Caller Actor actor, @PathVariable String key, @RequestBody @Valid Change change) {
        return approvals.save(actor, key, change);
    }

    @PostMapping("/v1/agents/{key}/tool-approvals")
    Receipt request(
            @Caller Actor actor,
            @PathVariable String key,
            @RequestHeader("Idempotency-Key") String idem,
            @RequestBody @Valid Run.Input input) {
        return approvals.request(actor, key, idem, input);
    }

    @GetMapping("/v1/tool-approvals/{id}")
    Receipt status(@Caller Actor actor, @PathVariable UUID id) {
        return approvals.status(actor, id);
    }

    @GetMapping("/admin/tool-approvals")
    List<Receipt> queue(
            @Caller Actor actor, @RequestParam(defaultValue = "false") boolean history) {
        return approvals.queue(actor, history);
    }

    @PostMapping("/admin/tool-approvals/{id}/decisions")
    Receipt decide(
            @Caller Actor actor, @PathVariable UUID id, @RequestBody @Valid Decision decision) {
        return approvals.decide(actor, id, decision);
    }
}
