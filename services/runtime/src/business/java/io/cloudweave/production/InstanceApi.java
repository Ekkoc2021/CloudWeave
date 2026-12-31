package io.cloudweave.production;

import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Caller;
import org.springframework.web.bind.annotation.*;

@RestController
record InstanceApi(Drain drain) {
    @GetMapping("/admin/instance/runtime")
    java.util.Map<String, Object> runtime(@Caller Actor actor) {
        return drain.runtime(actor);
    }

    @GetMapping("/admin/instance")
    Drain.View view(@Caller Actor actor) {
        return drain.view(actor);
    }

    @PutMapping("/admin/instance")
    Drain.View change(@Caller Actor actor, @RequestBody Drain.Change input) {
        return drain.change(actor, input);
    }
}
