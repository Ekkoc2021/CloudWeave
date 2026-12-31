package io.cloudweave.catalog;

import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Caller;

import org.springframework.web.bind.annotation.*;

@RestController
record CurrentActorApi() {
    @GetMapping("/v1/me")
    Actor me(@Caller Actor actor) {
        return actor;
    }
}
