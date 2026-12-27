package io.cloudweave.tool;

import io.cloudweave.identity.*;
import io.cloudweave.tool.McpContracts.*;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/admin/mcp")
record McpApi(McpDirectory directory) {
    @GetMapping("/servers")
    List<String> servers(@Caller Actor actor) {
        return directory.servers(actor);
    }

    @GetMapping("/servers/{alias}/tools")
    McpDirectory.Page discover(
            @Caller Actor actor,
            @PathVariable String alias,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "20") int limit) {
        return directory.discover(actor, alias, q, offset, limit);
    }

    @GetMapping("/registrations")
    List<McpDirectory.Registration> registrations(@Caller Actor actor) {
        return directory.registrations(actor);
    }

    @GetMapping("/reviews")
    List<McpDirectory.Review> reviews(@Caller Actor actor) {
        return directory.reviews(actor);
    }

    @PostMapping("/registrations")
    McpDirectory.Registration submit(@Caller Actor actor, @Valid @RequestBody Proposal proposal) {
        return directory.submit(actor, proposal);
    }

    @PostMapping("/registrations/{alias}/decision")
    McpDirectory.Registration decide(
            @Caller Actor actor,
            @PathVariable String alias,
            @Valid @RequestBody Decision decision) {
        return directory.decide(actor, alias, decision);
    }
}
