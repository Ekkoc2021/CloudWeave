package io.cloudweave.tool;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.tool.McpContracts.Proposal;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/admin/http-tools")
record HttpToolApi(McpDirectory directory, EnterpriseSettings settings, HttpTools http, Json json) {
    record Route(
            String server,
            String remote,
            String method,
            String path,
            String field,
            Set<String> fields,
            Map<String, String> joint,
            JsonNode schema,
            String issue) {}

    record Document(@NotBlank @Size(max = 262144) String source) {}

    record Submit(
            @NotNull @Valid Proposal proposal,
            @NotNull JsonNode schema,
            @NotNull @Size(max = 160) String pointer) {}

    @GetMapping
    List<Route> routes(@Caller Actor a) {
        a.manage();
        return list(a, null);
    }

    @PostMapping("/preview")
    List<Route> preview(@Caller Actor a, @Valid @RequestBody Document doc) {
        a.manage();
        return list(a, new OpenApiTools(doc.source(), json));
    }

    private List<Route> list(Actor a, OpenApiTools spec) {
        var result = new ArrayList<Route>();
        for (var op : settings.http()) {
            if (!op.project().equals(a.project())) continue;
            JsonNode schema = null;
            String issue = null;
            if (spec != null)
                try {
                    schema = spec.schema(op);
                    if (schema == null) continue;
                    http.verify(op, schema, "");
                } catch (Fault invalid) {
                    issue = invalid.getMessage();
                    schema = null;
                }
            result.add(
                    new Route(
                            op.server(),
                            op.remote(),
                            op.method(),
                            op.path(),
                            op.field(),
                            op.fields(),
                            settings.joint(a.project(), op.alias()),
                            schema,
                            issue));
        }
        return result;
    }

    @PostMapping("/registrations")
    McpDirectory.Registration register(@Caller Actor a, @RequestBody @Valid Submit request) {
        return directory.submitHttp(a, request.proposal(), request.schema(), request.pointer());
    }
}
