package io.cloudweave.governance;

import io.cloudweave.identity.*;
import java.util.*;
import java.time.LocalDate;

import org.springframework.web.bind.annotation.*;

@RestController
record StatementApi(UsageData usage, Identities identities) {
    @GetMapping("/admin/governance/statement")
    Map<String, Object> bill(@Caller Actor a, @RequestParam LocalDate day) {
        a.manage();
        identities.fresh(a);
        return usage.statement(new UsageData.DateRange(a.project(), day)).values();
    }
}
