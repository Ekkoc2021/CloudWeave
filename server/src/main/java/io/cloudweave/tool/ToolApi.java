package io.cloudweave.tool;

import io.cloudweave.identity.*;

import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
class ToolApi {
    private final ToolCatalog catalog;

    ToolApi(ToolCatalog catalog) {
        this.catalog = catalog;
    }

    /** Expose field names only, never provider addresses, credentials or object permissions. */
    @GetMapping("/admin/tools/parameters")
    Map<String, String> parameters(@Caller Actor actor) {
        actor.manage();
        return catalog.parameters(actor);
    }

    @GetMapping("/admin/tools")
    List<String> tools(@Caller Actor actor) {
        actor.manage();
        return catalog.allowed(actor);
    }
}
