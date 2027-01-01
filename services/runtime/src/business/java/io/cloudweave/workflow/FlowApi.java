package io.cloudweave.workflow;

import io.cloudweave.identity.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.runtime.Run;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
record FlowApi(Workflows flows) {
    @PostMapping("/v1/workflows/{key}/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Workflows.Brief create(
            @Caller Actor a,
            @PathVariable String key,
            @RequestParam long revision,
            @RequestHeader("Idempotency-Key") String idem,
            @Valid @RequestBody Run.Input body) {
        return flows.start(a, key, revision, idem, body);
    }

    @GetMapping("/v1/workflow-runs")
    List<Workflows.Brief> mine(@Caller Actor a) {
        return flows.recent(a);
    }

    @GetMapping("/v1/workflow-runs/{id}")
    Workflows.View read(@Caller Actor a, @PathVariable UUID id) {
        return flows.read(a, id);
    }

    @GetMapping("/admin/workflow-reviews")
    List<Workflows.ReviewItem> reviews(@Caller Actor a) {
        return flows.reviews(a);
    }

    @PostMapping("/v1/workflow-runs/{id}/decisions")
    Workflows.Brief decide(
            @Caller Actor a, @PathVariable UUID id, @RequestBody @Valid Workflows.Decision body) {
        return flows.decide(a, id, body);
    }

    @DeleteMapping("/v1/workflow-runs/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void erase(@Caller Actor a, @PathVariable UUID id) {
        flows.erase(a, id);
    }
}
