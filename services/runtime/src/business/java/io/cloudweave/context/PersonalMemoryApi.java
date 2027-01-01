package io.cloudweave.context;

import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.common.*;
import io.cloudweave.governance.ProjectRulesPort;
import io.cloudweave.identity.*;
import io.cloudweave.production.Guard;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

@RestController
record PersonalMemoryApi(PersonalMemory personal) {
    @GetMapping("/v1/agents/{agent}/memories")
    PersonalMemory.Page list(@Caller Actor a, @PathVariable String agent) {
        return personal.list(a, agent);
    }

    @PutMapping("/v1/agents/{agent}/memories/{slot}")
    PersonalMemory.Entry pin(
            @Caller Actor a,
            @PathVariable String agent,
            @PathVariable String slot,
            @Valid @RequestBody PersonalMemory.Pin change) {
        return personal.pin(a, agent, slot, change);
    }

    @PostMapping("/v1/agents/{agent}/memories/{slot}/review")
    PersonalMemory.Entry review(
            @Caller Actor a,
            @PathVariable String agent,
            @PathVariable String slot,
            @Valid @RequestBody PersonalMemory.Review request) {
        return personal.review(a, agent, slot, request);
    }

    record Quarantine(@NotNull UUID id, @Positive long expectedRevision) {}

    @PostMapping("/v1/agents/{agent}/memories/{slot}/quarantine")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void quarantine(
            @Caller Actor a,
            @PathVariable String agent,
            @PathVariable String slot,
            @Valid @RequestBody Quarantine request) {
        personal.quarantine(a, agent, slot, request.id(), request.expectedRevision());
    }

    @DeleteMapping("/v1/memories/{id}")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void remove(@Caller Actor a, @PathVariable UUID id, @RequestParam long revision) {
        personal.remove(a, id, revision);
    }
}
