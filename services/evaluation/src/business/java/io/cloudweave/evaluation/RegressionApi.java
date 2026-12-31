package io.cloudweave.evaluation;

import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Caller;

import jakarta.validation.Valid;
import io.cloudweave.evaluation.RegressionContract.*;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/agents/{key}/regression")
class RegressionApi {
    private final RegressionGate gate;

    RegressionApi(RegressionGate gate) {
        this.gate = gate;
    }

    @GetMapping
    View inspect(@Caller Actor actor, @PathVariable String key) {
        return gate.inspect(actor, key);
    }

    @PutMapping
    View bind(@Caller Actor actor, @PathVariable String key, @Valid @RequestBody Bind input) {
        return gate.bind(actor, key, input);
    }

    @PostMapping("/run")
    View start(@Caller Actor actor, @PathVariable String key, @Valid @RequestBody Start input) {
        return gate.start(actor, key, input);
    }
}
