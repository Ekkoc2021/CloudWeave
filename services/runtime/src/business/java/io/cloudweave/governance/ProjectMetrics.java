package io.cloudweave.governance;

import io.cloudweave.identity.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

/** Scrape one authenticated project. No prompt, run ID, user, model or tenant labels. */
@RestController
record ProjectMetrics(Identities identities, Operations operations) {
    @GetMapping(
            value = "/admin/governance/metrics",
            produces = "text/plain;version=0.0.4;charset=utf-8")
    String metrics(@Caller Actor a) {
        a.manage();
        identities.fresh(a);
        var data = operations.overview(a.project(), 5);
        var out = new StringBuilder();
        append(out, "traffic", data, "qps", "rpm", "requests", "rejected");
        append(
                out,
                "runs",
                data,
                "runs",
                "failures",
                "p50",
                "p95",
                "p99",
                "queue_p95",
                "lock_p95_us");
        append(out, "load", data, "queued", "running", "searches", "limit");
        append(
                out,
                "usage",
                data,
                "tpm",
                "daily_nano",
                "calls",
                "downgraded",
                "blocked",
                "estimates",
                "stale",
                "unpriced");
        gauge(out, "alerts", ((List<?>) data.get("alerts")).size());
        return out.toString();
    }

    private static void append(
            StringBuilder out, String group, Map<String, Object> data, String... fields) {
        var values = (Map<?, ?>) data.get(group);
        for (String field : fields)
            if (values.get(field) instanceof Number v) {
                var unit = field.matches("p[0-9]+|queue_p95") ? "_ms" : "";
                gauge(out, group + "_" + field + unit, v.longValue());
            }
    }

    private static void gauge(StringBuilder out, String field, long value) {
        String name = "cloudweave_" + field;
        out.append("# TYPE ")
                .append(name)
                .append(" gauge\n")
                .append(name)
                .append(' ')
                .append(value)
                .append('\n');
    }
}
