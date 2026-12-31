package io.cloudweave.knowledge;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.Drain;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/admin/heat")
record HeatApi(DocumentHeat heat) {
    @GetMapping
    List<DocumentHeat.View> list(@Caller Actor a) {
        return heat.plans(a);
    }

    @PutMapping("/{kb}")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void configure(
            @Caller Actor a,
            @PathVariable String kb,
            @Valid @RequestBody DocumentHeat.Change change) {
        heat.configure(a, kb, change);
    }

    @GetMapping("/{kb}")
    List<Map<String, Object>> hot(@Caller Actor a, @PathVariable String kb) {
        return heat.list(a, kb);
    }

    @PostMapping("/{kb}/refresh")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void refresh(@Caller Actor a, @PathVariable String kb) {
        heat.refresh(a, kb);
    }
}
