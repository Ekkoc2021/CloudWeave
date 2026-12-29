package io.cloudweave.evaluation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.*;
import com.fasterxml.jackson.databind.type.LogicalType;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;

@RestController
@RequestMapping("/admin/evaluations/alerts")
class EvaluationAlertsApi {
    record ScanJob(UUID job) {}

    record Empty() {}

    private static final int LIMIT = 4096;
    private final ObjectMapper strict;
    private final AlertCases cases;
    private final AlertMonitoring monitor;

    EvaluationAlertsApi(Json json, AlertCases cases, AlertMonitoring monitor) {
        this.cases = cases;
        this.monitor = monitor;
        strict =
                json.mapper()
                        .copy()
                        .enable(
                                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                                DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS,
                                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                                DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
                        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        for (var type : List.of(LogicalType.Float, LogicalType.Integer, LogicalType.Boolean))
            strict.coercionConfigFor(type)
                    .setCoercion(CoercionInputShape.String, CoercionAction.Fail);
        strict.coercionConfigFor(LogicalType.Boolean)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        for (var numeric : List.of(LogicalType.Float, LogicalType.Integer))
            strict.coercionConfigFor(numeric)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        for (var shape :
                List.of(
                        CoercionInputShape.Integer,
                        CoercionInputShape.Float,
                        CoercionInputShape.Boolean))
            strict.coercionConfigFor(LogicalType.Textual).setCoercion(shape, CoercionAction.Fail);
    }

    private <T> T body(Actor a, HttpServletRequest r, Class<T> type) {
        a.manage();
        try {
            var bytes = r.getInputStream().readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) throw new Fault(413, "ALERT_SIZE", "告警请求最多 4 KiB");
            var value = strict.readValue(bytes, type);
            if (value == null) throw Fault.invalid("缺少告警参数");
            return value;
        } catch (IOException ex) {
            throw Fault.invalid("请检查告警请求的 JSON 字段与类型");
        }
    }

    @GetMapping
    AlertCases.Page list(@Caller Actor a, @RequestParam(defaultValue = "0") int offset) {
        return cases.list(a, offset);
    }

    @GetMapping("/{id}")
    AlertCases.Detail detail(@Caller Actor a, @PathVariable UUID id) {
        return cases.detail(a, id);
    }

    @PostMapping(value = "/rules", consumes = "application/json")
    AlertMonitoring.Rule create(@Caller Actor a, HttpServletRequest r) {
        return monitor.create(a, body(a, r, AlertScoring.Spec.class));
    }

    @PostMapping(value = "/rules/{id}/scan", consumes = "application/json")
    AlertMonitoring.Scan scan(@Caller Actor a, @PathVariable UUID id, HttpServletRequest r) {
        return monitor.scan(a, id, body(a, r, ScanJob.class).job);
    }

    @PostMapping(value = "/rules/{id}/stop", consumes = "application/json")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void stop(@Caller Actor a, @PathVariable UUID id, HttpServletRequest r) {
        body(a, r, Empty.class);
        monitor.stop(a, id);
    }

    @PostMapping(value = "/{id}/read", consumes = "application/json")
    AlertCases.Summary read(@Caller Actor a, @PathVariable UUID id, HttpServletRequest r) {
        return cases.read(a, id, body(a, r, AlertCases.Version.class));
    }

    @PostMapping(value = "/{id}/regression", consumes = "application/json")
    AlertCases.Summary regression(@Caller Actor a, @PathVariable UUID id, HttpServletRequest r) {
        return cases.regression(a, id, body(a, r, AlertCases.Version.class));
    }

    @PostMapping(value = "/{id}/verify", consumes = "application/json")
    AlertCases.Summary verify(@Caller Actor a, @PathVariable UUID id, HttpServletRequest r) {
        return cases.verify(a, id, body(a, r, AlertCases.Verify.class));
    }

    @PostMapping(value = "/{id}/review", consumes = "application/json")
    AlertCases.Summary review(@Caller Actor a, @PathVariable UUID id, HttpServletRequest r) {
        return cases.review(a, id, body(a, r, AlertCases.Review.class));
    }
}
