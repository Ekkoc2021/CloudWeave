package io.cloudweave.evaluation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalInputs.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.identity.*;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;

@RestController
@RequestMapping("/admin/evaluations")
public class EvaluationApi {
    private static final int LIMIT = 1024 * 1024;
    private final ObjectMapper strict;
    private final EvaluationService service;

    private final StudyService studies;
    private final ContinuousEvaluation plans;
    private final ReleaseAdmission admission;
    private final ProbeService probes;
    private final BlindReview blind;

    EvaluationApi(
            EvaluationService service,
            Json json,
            StudyService studies,
            ContinuousEvaluation plans,
            BlindReview blind,
            ProbeService probes,
            ReleaseAdmission admission) {
        this.probes = probes;
        this.blind = blind;
        this.admission = admission;
        this.plans = plans;
        this.studies = studies;
        this.service = service;
        this.strict =
                json.mapper()
                        .copy()
                        .enable(
                                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                                DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS,
                                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        for (var type : List.of(LogicalType.Float, LogicalType.Integer, LogicalType.Boolean))
            this.strict
                    .coercionConfigFor(type)
                    .setCoercion(CoercionInputShape.String, CoercionAction.Fail);
        strict.coercionConfigFor(LogicalType.Boolean)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        for (var shape :
                List.of(
                        CoercionInputShape.Integer,
                        CoercionInputShape.Float,
                        CoercionInputShape.Boolean))
            strict.coercionConfigFor(LogicalType.Textual).setCoercion(shape, CoercionAction.Fail);
    }

    // Body size and schema are checked before taking a transaction or a JDBC connection.
    private <T> T read(HttpServletRequest request, Class<T> type) {
        try {
            if (request.getContentLengthLong() > LIMIT) throw large();
            byte[] bytes = request.getInputStream().readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) throw large();
            var parsed = strict.readValue(bytes, type);
            if (parsed == null) throw Fault.invalid("请求体不能为空");
            return parsed;
        } catch (IOException ex) {
            throw Fault.invalid("评测请求必须是字段和类型正确的 JSON");
        }
    }

    private static Fault large() {
        return new Fault(413, "EVAL_SIZE", "单次提交最多 1 MiB");
    }

    @PostMapping(value = "/admission", consumes = "application/json")
    public ReleaseAdmission.Verdict checkAdmission(@Caller Actor a, HttpServletRequest request) {
        a.manage();
        return admission.check(a, read(request, ReleaseAdmission.Request.class));
    }

    @GetMapping("/plans")
    public ContinuousEvaluation.Page plans(
            @Caller Actor a, @RequestParam(defaultValue = "0") int offset) {
        return plans.list(a, offset);
    }

    @PostMapping(value = "/plans", consumes = "application/json")
    public ContinuousEvaluation.Entry propose(@Caller Actor a, HttpServletRequest request) {
        a.manage();
        return plans.create(a, read(request, ContinuousEvaluation.Spec.class));
    }

    @PostMapping("/plans/{id}/approve")
    public ContinuousEvaluation.Entry approve(@Caller Actor a, @PathVariable UUID id) {
        return plans.decide(a, id, true);
    }

    @PostMapping("/plans/{id}/stop")
    public ContinuousEvaluation.Entry stop(@Caller Actor a, @PathVariable UUID id) {
        return plans.decide(a, id, false);
    }

    @GetMapping("/studies/modules")
    public List<StudyService.ModuleInfo> modules(@Caller Actor a) {
        return studies.modules(a);
    }

    @GetMapping("/studies")
    public List<StudyService.Summary> history(@Caller Actor a) {
        return studies.history(a);
    }

    @PostMapping(value = "/studies", consumes = "application/json")
    public StudyService.Result study(@Caller Actor a, HttpServletRequest request) {
        a.manage();
        return studies.assess(a, read(request, StudyService.Request.class), strict);
    }

    @PostMapping("/blind")
    public Map<String, UUID> createBlind(@Caller Actor a, HttpServletRequest request) {
        a.manage();
        return Map.of("id", blind.create(a, read(request, BlindReview.Start.class)));
    }

    @GetMapping("/blind")
    public List<BlindReview.Entry> blinds(
            @Caller Actor a, @RequestParam(defaultValue = "0") int offset) {
        return blind.list(a, offset);
    }

    @GetMapping("/blind/{id}")
    public BlindReview.View blind(@Caller Actor a, @PathVariable UUID id) {
        return blind.view(a, id);
    }

    @PostMapping("/blind/{id}/vote")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void vote(@Caller Actor a, @PathVariable UUID id, HttpServletRequest request) {
        a.manage();
        blind.vote(a, id, read(request, BlindReview.Ballot.class));
    }

    @PostMapping("/blind/{id}/cancel")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void cancelBlind(@Caller Actor a, @PathVariable UUID id) {
        blind.cancel(a, id);
    }

    @GetMapping("/probes/modules")
    public List<ProbeRegistry.Module> probes(@Caller Actor a) {
        return probes.modules(a);
    }

    @GetMapping("/probes")
    public List<ProbeService.Recent> recent(@Caller Actor a) {
        return probes.list(a);
    }

    @GetMapping("/probes/{id}")
    public ProbeService.Result probe(@Caller Actor a, @PathVariable UUID id) {
        return probes.get(a, id, strict);
    }

    @PostMapping(value = "/probes", consumes = "application/json")
    public ProbeService.Receipt submit(
            @Caller Actor a,
            @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        a.manage();
        return probes.submit(a, key, read(request, ProbeService.Request.class), strict);
    }

    @GetMapping("/suites")
    public List<Suite> list(@Caller Actor a, @RequestParam(defaultValue = "0") int offset) {
        a.manage();
        return service.list(a, offset);
    }

    @PostMapping(value = "/suites", consumes = "application/json")
    public Suite save(@Caller Actor a, HttpServletRequest request) {
        a.manage();
        return service.save(a, read(request, Draft.class));
    }

    @GetMapping("/jobs")
    public List<Job> jobs(@Caller Actor a, @RequestParam(defaultValue = "0") int offset) {
        a.manage();
        return service.jobs(a, offset);
    }

    @PostMapping(value = "/jobs", consumes = "application/json")
    public Job start(
            @Caller Actor a,
            @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        a.manage();
        return service.start(a, key, read(request, Launch.class));
    }

    @GetMapping("/jobs/{id}")
    public Detail detail(@Caller Actor a, @PathVariable UUID id) {
        a.manage();
        return service.detail(a, id);
    }

    @PostMapping("/jobs/{id}/cancel")
    public Detail cancel(@Caller Actor a, @PathVariable UUID id) {
        a.manage();
        return service.cancel(a, id);
    }

    @PostMapping(value = "/insights", consumes = "application/json")
    public EvalTrends.Result insights(@Caller Actor a, HttpServletRequest request) {
        a.manage();
        return service.insights(a, read(request, EvalTrends.Request.class).checked());
    }

    @GetMapping("/jobs/{id}/compare")
    public EvalReports.Comparison compare(
            @Caller Actor a, @PathVariable UUID id, @RequestParam UUID baseline) {
        a.manage();
        return service.compare(a, id, baseline);
    }

    @PostMapping(value = "/jobs/{id}/review", consumes = "application/json")
    public Review review(@Caller Actor a, @PathVariable UUID id, HttpServletRequest request) {
        a.manage();
        return service.review(a, id, read(request, Decision.class));
    }
}
