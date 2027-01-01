package io.cloudweave.model;

import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Caller;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/models/capacity")
class PoolApi {
    private final PoolCatalog catalog;

    PoolApi(PoolCatalog catalog) { this.catalog = catalog; }

    @GetMapping("/pool")
    PoolCatalog.View read(@Caller Actor actor) {
        return catalog.read(actor);
    }

    @PutMapping("/pool")
    PoolCatalog.View save(@Caller Actor actor, @RequestBody PoolCatalog.Update update) {
        return catalog.save(actor, update);
    }
}
