package io.cloudweave.workflow;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.*;
import io.cloudweave.workflow.TicketPort.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/admin/dispatches")
record TicketApi(TicketOutbox tickets, DispatchLedger ledger) {
    @GetMapping
    List<Map<String, Object>> list(@Caller Actor a, @RequestParam Map<String, String> filters) {
        return ledger.list(a, filters);
    }

    @GetMapping("/page")
    DispatchLedger.Page page(@Caller Actor a, @RequestParam Map<String, String> filters) {
        return ledger.page(a, filters);
    }

    @GetMapping("/{id}/decisions")
    List<Map<String, Object>> history(@Caller Actor a, @PathVariable UUID id) {
        return tickets.history(a, id);
    }

    @PostMapping("/{id}/compensate")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void compensate(
            @Caller Actor a, @PathVariable UUID id, @RequestBody @Valid TicketOutbox.Decision d) {
        tickets.decide(a, id, d, true);
    }

    @PostMapping("/{id}/verify")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void verify(
            @Caller Actor a, @PathVariable UUID id, @RequestBody @Valid TicketOutbox.Decision d) {
        tickets.decide(a, id, d, false);
    }
}
