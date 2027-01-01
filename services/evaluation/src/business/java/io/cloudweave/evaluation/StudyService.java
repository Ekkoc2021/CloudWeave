package io.cloudweave.evaluation;

import com.fasterxml.jackson.databind.*;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.identity.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.time.Instant;
import java.util.*;

@Service
class StudyService {
    record ModuleInfo(int phase, String kind, String title, String hint, Object example) {}

    record Request(String kind, List<UUID> jobs, JsonNode input) {}

    record Summary(
            UUID id,
            Instant createdAt,
            String kind,
            int phase,
            boolean passed,
            JsonNode metrics,
            List<UUID> jobs) {}

    record Result(UUID id, boolean advisoryOnly, Assessment assessment) {}

    private final Map<String, EvaluationModule<?>> modules;
    private final EvaluationService evaluation;
    private final EvalStore store;
    private final JdbcTemplate db;
    private final Audit audit;
    private final Json json;
    private final CatalogPort catalog;

    StudyService(
            List<EvaluationModule<?>> registry,
            EvaluationService evaluation,
            EvalStore store,
            JdbcTemplate db,
            Audit audit,
            Json json,
            CatalogPort catalog) {
        this.evaluation = evaluation;
        this.store = store;
        this.db = db;
        this.audit = audit;
        this.json = json;
        this.catalog = catalog;
        var index = new TreeMap<String, EvaluationModule<?>>();
        for (var m : registry) {
            if (!m.kind().matches("[A-Z][A-Z_]{0,39}") || index.put(m.kind(), m) != null)
                throw new IllegalStateException("重复或无效的专项评测类型");
        }
        this.modules = Collections.unmodifiableMap(index);
    }

    List<ModuleInfo> modules(Actor a) {
        evaluation.check(a);
        return modules.values().stream()
                .sorted(Comparator.comparingInt(EvaluationModule::phase))
                .map(m -> new ModuleInfo(m.phase(), m.kind(), m.title(), m.hint(), m.example()))
                .toList();
    }

    List<Summary> history(Actor a) {
        evaluation.check(a);
        return db.query(
                """
                select id,created_at,kind,phase,passed,metrics,jobs from cw_eval_study
                where project=? and client=? and actor=? order by created_at desc,id limit 40
                """,
                (rs, n) ->
                        new Summary(
                                rs.getObject("id", UUID.class),
                                rs.getTimestamp("created_at").toInstant(),
                                rs.getString("kind"),
                                rs.getInt("phase"),
                                rs.getBoolean("passed"),
                                json.read(rs.getString("metrics"), JsonNode.class),
                                List.of((UUID[]) rs.getArray("jobs").getArray())),
                a.project(),
                a.client(),
                a.user());
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ, timeout = 20)
    public Result assess(Actor a, Request request, ObjectMapper strict) {
        evaluation.check(a);
        var module = request.kind() == null ? null : modules.get(request.kind());
        if (module == null || request.input() == null || !request.input().isObject())
            throw Fault.invalid("请选择已注册的专项和结构化输入");
        var ids = request.jobs() == null ? List.<UUID>of() : request.jobs();
        if (ids.size() > 24
                || ids.stream().anyMatch(Objects::isNull)
                || new HashSet<>(ids).size() != ids.size()) throw Fault.invalid("最多选择 24 个不同的完成批次");
        Assessment result = run(module, strict, request.input(), context(a, ids));
        if (json.write(result).length() > 512000) throw Fault.invalid("请缩小分析范围或减少输入内容");
        UUID id = UUID.randomUUID();
        db.update(
                """
                insert into cw_eval_study(id,project,client,actor,kind,phase,jobs,passed,metrics)
                values(?,?,?,?,?,?,?::uuid[],?,?::jsonb)
                """,
                id,
                a.project(),
                a.client(),
                a.user(),
                module.kind(),
                module.phase(),
                ids.toArray(UUID[]::new),
                result.passed(),
                json.write(result.metrics()));
        audit.record(a, "evaluation.study", id + "/" + module.kind());
        return new Result(id, true, result);
    }

    EvaluationContext context(Actor a, List<UUID> ids) {
        var suites = new HashMap<UUID, Suite>();
        var releases = new HashMap<UUID, AgentSpec>();
        var jobs = new ArrayList<Detail>();
        for (UUID id : ids) {
            var job = store.job(a, id, false);
            if (!job.complete()) throw Fault.conflict("只能使用完成批次");
            suites.computeIfAbsent(job.suiteId(), k -> store.suite(a, k));
            if (job.live())
                releases.computeIfAbsent(
                        job.releaseId(), k -> catalog.version(a, job.agentKey(), k).spec());
            jobs.add(evaluation.readJob(a, job));
        }
        return new EvaluationContext(a, jobs, suites, releases);
    }

    private static <I extends Record> Assessment run(
            EvaluationModule<I> module,
            ObjectMapper mapper,
            JsonNode input,
            EvaluationContext context) {
        I typed;
        try {
            typed = mapper.treeToValue(input, module.inputType());
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
            throw Fault.invalid("专项输入字段或类型有误，请参照示例");
        }
        return module.assess(typed, context);
    }
}
