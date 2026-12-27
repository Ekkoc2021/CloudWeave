package io.cloudweave.tool;

import io.cloudweave.identity.*;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
class ToolApi {
    private final ToolCatalog catalog;

    ToolApi(ToolCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/admin/tools")
    List<String> tools(@Caller Actor actor) {
        actor.manage();
        return catalog.allowed(actor);
    }
}
