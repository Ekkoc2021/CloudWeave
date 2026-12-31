package io.cloudweave.workflow;

import io.cloudweave.identity.*;
import java.util.*;
import io.cloudweave.registry.Registry;
import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

@RestController
record WorkflowCatalogApi(FlowCatalog catalog) {
    @GetMapping("/admin/workflows")
    List<Registry.Item<FlowCatalog.Plan>> history(@Caller Actor a) {
        return catalog.history(a);
    }

    @PutMapping("/admin/workflows/{key}")
    Registry.Item<FlowCatalog.Plan> publish(
            @Caller Actor a,
            @PathVariable String key,
            @RequestBody @Valid FlowCatalog.Change body) {
        return catalog.publish(a, key, body);
    }

    @GetMapping("/v1/workflows")
    List<FlowCatalog.Entry> available(@Caller Actor a) {
        return catalog.visible(a);
    }
}
