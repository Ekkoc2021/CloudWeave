package io.cloudweave.evaluation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

@Service
class ProbeService {
    record Request(
            String kind, String judgeKey, List<UUID> jobs, JsonNode input, boolean consent) {}

    record Receipt(UUID id, UUID runId, UUID releaseId) {}

    record Recent(UUID id, String kind, Instant createdAt) {}

    record Result(
            UUID id,
            UUID runId,
            UUID releaseId,
            String kind,
            String status,
            boolean advisoryOnly,
            Assessment assessment) {}

    private record Saved(Request request, UUID runId, UUID releaseId) {}

    private static final String OWNED = " project=? and client=? and actor=? ";
    private final EvaluationService evaluation;
    private final StudyService studies;
    private final RunStore runs;
    private final Catalog catalog;
    private final JdbcTemplate db;
    private final ProbeRegistry registry;
    private final Json json;
    private final Audit audit;
    private final boolean enabled;
    private final int limit;

    ProbeService(
            EvaluationService evaluation,
            StudyService studies,
            RunStore runs,
            Catalog catalog,
            JdbcTemplate db,
            ProbeRegistry registry,
            Json json,
            Audit audit,
            @Value("${cw.evaluation.live-enabled:true}") boolean live,
            @Value("${cw.evaluation.probes-enabled:false}") boolean enabled,
            @Value("${cw.evaluation.probes-max-active:2}") int limit) {
        this.evaluation = evaluation;
        this.studies = studies;
        this.runs = runs;
        this.catalog = catalog;
        this.db = db;
        this.registry = registry;
        this.json = json;
        this.audit = audit;
        this.enabled = enabled && live;
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("研判并行上限为 1–20");
        this.limit = limit;
    }

    List<ProbeRegistry.Module> modules(Actor a) {
        evaluation.check(a);
        return enabled ? registry.modules() : List.of();
    }

    List<Recent> list(Actor a) {
        evaluation.check(a);
        return db.query(
                "select id,request->>'kind',created_at from cw_eval_probe where "
                        + OWNED
                        + "order by created_at desc limit 30",
                (r, n) ->
                        new Recent(
                                r.getObject(1, UUID.class),
                                r.getString(2),
                                r.getTimestamp(3).toInstant()),
                a.project(),
                a.client(),
                a.user());
    }

    @Transactional
    public Receipt submit(Actor a, String key, Request request, ObjectMapper strict) {
        evaluation.check(a);
        if (!enabled) throw Fault.forbidden();
        if (!request.consent
                || !key.matches("[a-zA-Z0-9._-]{8,100}")
                || request.input == null
                || !request.input.isObject()
                || request.jobs == null
                || request.jobs.size() > 1
                || request.jobs.stream().anyMatch(Objects::isNull))
            throw Fault.invalid("需明确同意调用、有效幂等键、研判输入和至多一个批次");
        var definition = registry.get(request.kind);
        Json.key(request.judgeKey);
        var context = studies.context(a, request.jobs);
        if (context.jobs().stream().anyMatch(j -> request.judgeKey.equals(j.job().agentKey())))
            throw Fault.invalid("裁判不能与被测应用相同");
        Object data = prepare(definition, request.input, context, strict);
        String message = json.write(Map.of("probe", request.kind, "payload", data));
        if (message.length() > 16000) throw Fault.invalid("请缩小研判输入");
        // Only serialize local admission. The worker does the network call after commit.
        db.queryForList(
                "select pg_advisory_xact_lock(hashtextextended('cw.probe.' || ?,0))", a.project());
        var previous =
                db.query(
                        "select id,run_id,release_id,request=?::jsonb from cw_eval_probe where "
                                + OWNED
                                + "and idem=?",
                        (r, n) -> {
                            if (!r.getBoolean(4)) throw Fault.conflict("同一幂等键对应不同的研判");
                            return new Receipt(
                                    r.getObject(1, UUID.class),
                                    r.getObject(2, UUID.class),
                                    r.getObject(3, UUID.class));
                        },
                        json.write(request),
                        a.project(),
                        a.client(),
                        a.user(),
                        key);
        if (!previous.isEmpty()) {
            var receipt = previous.get(0);
            runs.require(a, receipt.runId);
            return receipt;
        }
        var version = catalog.version(a, request.judgeKey, null);
        var spec = version.spec();
        if (spec.mode() != AgentSpec.Mode.CHAT
                || spec.studio() != null
                || spec.memoryRef() != null
                || !spec.tools().isEmpty()
                || !spec.skill().isBlank()
                || spec.skillRef() != null
                || spec.knowledgeBase() != null) throw Fault.invalid("请选择无扩展的已发布 CHAT 独立裁判");
        int active =
                db.queryForObject(
                        """
                        select count(*) from cw_eval_probe p join cw_run r on r.id=p.run_id
                        where p.project=? and r.status in ('queued','running')
                        """,
                        Integer.class,
                        a.project());
        if (active >= limit) throw new Fault(429, "PROBE_LIMIT", "项目研判并行数已达上限");
        // A lost admission reply must address the same run even if our local transaction rolls back.
        var id = UUID.nameUUIDFromBytes(json.write(List.of("probe", a.project(), a.client(), a.user(), key))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var run =
                runs.evaluate(
                        a,
                        request.judgeKey,
                        version.id(),
                        id,
                        0,
                        new Run.Input(message, null, Map.of()),
                        true);
        db.update(
                """
                insert into cw_eval_probe(id,project,client,actor,idem,request,run_id,release_id)
                values (?,?,?,?,?,?::jsonb,?,?)
                """,
                id,
                a.project(),
                a.client(),
                a.user(),
                key,
                json.write(request),
                run.runId(),
                version.id());
        audit.record(a, "evaluation.probe." + request.kind, id.toString());
        return new Receipt(id, run.runId(), version.id());
    }

    Result get(Actor a, UUID id, ObjectMapper strict) {
        evaluation.check(a);
        var row =
                db
                        .query(
                                "select request,run_id,release_id from cw_eval_probe where "
                                        + OWNED
                                        + "and id=?",
                                (r, n) ->
                                        new Saved(
                                                json.read(r.getString(1), Request.class),
                                                r.getObject(2, UUID.class),
                                                r.getObject(3, UUID.class)),
                                a.project(),
                                a.client(),
                                a.user(),
                                id)
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        var run = runs.require(a, row.runId);
        var context = studies.context(a, row.request.jobs);
        String status = run.status().toUpperCase(Locale.ROOT);
        Assessment assessment = null;
        if ("COMPLETED".equals(status)) {
            try {
                assessment =
                        interpret(
                                registry.get(row.request.kind),
                                row.request.input,
                                context,
                                strict,
                                ProbeRegistry.parse(run.answer()));
                status = "DONE";
            } catch (Fault bad) {
                if (bad.status != 400) throw bad;
                status = "INVALID_OUTPUT";
            }
        } else if (run.terminal())
            status =
                    run.error() != null && "INVALID_ASSESSMENT".equals(run.error().code())
                            ? "INVALID_OUTPUT"
                            : "FAILED";
        return new Result(id, row.runId, row.releaseId, row.request.kind, status, true, assessment);
    }

    private static <I extends Record> I typed(
            ProbeDefinition<I> d, JsonNode in, ObjectMapper strict) {
        try {
            return strict.treeToValue(in, d.inputType());
        } catch (JsonProcessingException | IllegalArgumentException bad) {
            throw Fault.invalid("研判输入类型或字段错误");
        }
    }

    private static <I extends Record> Object prepare(
            ProbeDefinition<I> d, JsonNode in, EvaluationContext c, ObjectMapper strict) {
        return d.prepare(typed(d, in, strict), c);
    }

    private static <I extends Record> Assessment interpret(
            ProbeDefinition<I> d,
            JsonNode in,
            EvaluationContext c,
            ObjectMapper strict,
            JsonNode reply) {
        return d.interpret(typed(d, in, strict), c, reply);
    }
}
