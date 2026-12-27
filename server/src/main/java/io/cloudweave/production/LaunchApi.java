package io.cloudweave.production;

import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/launch")
record LaunchApi(LaunchRules rules) {
    @GetMapping
    LaunchRules.Version get(@Caller Actor actor) {
        actor.own();
        return rules.current(actor.project());
    }

    @PutMapping
    LaunchRules.Version update(
            @Caller Actor actor, @Valid @RequestBody Registry.Change<LaunchPolicy> change) {
        return rules.save(actor, change);
    }
}
