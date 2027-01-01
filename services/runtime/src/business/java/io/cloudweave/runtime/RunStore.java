package io.cloudweave.runtime;

import io.cloudweave.catalog.ApiOutput;
import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.catalog.ToolInputContract;
import io.cloudweave.common.*;
import io.cloudweave.governance.Admission;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.tool.ToolApprovalsPort;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Service
public class RunStore implements RunStorePort {
    private final JdbcTemplate db;
    private final RunSignals signals;
    private final ReasoningWindow thinking;
    private final Json json;
    private final Identities identities;
    private final CatalogPort catalog;
    private final Admission admission;
    private final ToolInputContract toolInputs;
    private final ToolApprovalsPort approvals;
    private final io.cloudweave.production.Guard guard;
    private final io.cloudweave.production.RolloutsPort rollouts;

    RunStore(
            JdbcTemplate db,
            Json json,
            Identities identities,
            CatalogPort catalog,
            ToolInputContract toolInputs,
            ToolApprovalsPort approvals,
            Admission admission,
            io.cloudweave.production.Guard guard,
            io.cloudweave.production.RolloutsPort rollouts,
            RunSignals signals,
            ReasoningWindow thinking) {
        this.thinking = thinking;
        this.signals = signals;
        this.guard = guard;
        this.rollouts = rollouts;
        this.db = db;
        this.identities = identities;
        this.json = json;
        this.catalog = catalog;
        this.toolInputs = toolInputs;
        this.approvals = approvals;
        this.admission = admission;
    }

    record Invocation(Run run, boolean stream) {}

    // Check the actual pinned version (including canaries and retries) before commit.
    // Negotiation failures roll back the run, quota reservation and ticket consumption.
    @Transactional
    public Invocation invoke(
            Actor actor, String key, String idem, Run.Input input, Boolean stream) {
        var run = create(actor, key, idem, input);
        return new Invocation(run, output(actor, run).negotiate(stream));
    }

    public ApiOutput.View output(Actor actor, Run run) {
        return release(actor, run.agentKey(), run.releaseId(), false)
                .spec()
                .outputPolicy()
                .forCaller(actor);
    }

    public Run requireDiagnostics(Actor actor, UUID id) {
        var run = require(actor, id);
        if (!actor.admin()) {
            var mode = output(actor, run).steps();
            if (mode == ApiOutput.Delivery.OFF
                    || (mode == ApiOutput.Delivery.FINAL && !run.terminal()))
                throw Fault.forbidden();
        }
        return run;
    }

    // Serialise admission only. Never hold this lock during retrieval, streaming or model calls.
    @Transactional
    public Run create(Actor a, String key, String idem, Run.Input input) {
        return admit(a, key, idem, input, null, null, null, null);
    }

    @Transactional
    public Run child(
            Actor a, String key, UUID release, Run.Input input, UUID flow, String node, int slot) {
        // The colon is reserved to internal keys. External Idempotency-Key values never share this
        // space.
        return admit(
                a, key, "wf:" + flow + ":" + node + ":" + slot, input, release, flow, node, slot);
    }

    /**
     * Commit admission and the parent's receipt together. A successful handoff has its own
     * deadline, authorization and cancellation. No worker waits on another worker.
     */
    @Transactional
    public Run dispatch(Execution parent) {
        var binding = parent.spec.delegate();
        var actor = parent.actor;
        var root = parent.task.run();
        var child =
                admit(
                        actor,
                        binding.agent(),
                        "agent:" + root.runId(),
                        new Run.Input(
                                parent.task.input().message(),
                                null,
                                binding.project(parent.task.input().inputs())),
                        binding.release(),
                        null,
                        null,
                        null);
        // Resolve the live head after durable admission. A mismatch rolls the local transaction back.
        if (!binding.release().equals(catalog.availableVersion(actor, binding.agent(), null).id()))
            throw Fault.conflict("目标版本已切换，未提交子任务");
        catalog.validateDelegate(actor, root.agentKey(), parent.spec);
        guard.before(parent, io.cloudweave.catalog.Delegate.TOOL);
        emit(
                root.runId(),
                "agent.dispatched",
                Map.of(
                        "childRunId",
                        child.runId(),
                        "agentKey",
                        binding.agent(),
                        "releaseId",
                        binding.release()));
        return child;
    }

    /** Internal-only evaluation keys are stable across a lost remote admission reply. */
    @Transactional
    public Run evaluate(
            Actor a,
            String key,
            UUID release,
            UUID job,
            int position,
            Run.Input input,
            boolean judge) {
        a.manage();
        if (input.conversationId() != null || input.message().length() > 16000)
            throw Fault.invalid("评测输入须独立且不超过16000字");
        return admit(
                a,
                key,
                (judge ? "ej:" : "ev:") + job + ":" + position,
                input,
                Objects.requireNonNull(release),
                null,
                null,
                null);
    }

    /** Reserved namespace. Public run keys never contain a colon. */
    @Transactional
    public Run assess(Actor a, String key, UUID release, UUID test, String questions) {
        a.manage();
        if (questions.length() > 16000) throw Fault.invalid("题集过长");
        return admit(
                a,
                key,
                "qa:" + test,
                new Run.Input(questions, null, null),
                Objects.requireNonNull(release),
                null,
                null,
                null);
    }

    private Run admit(
            Actor a,
            String key,
            String idem,
            Run.Input input,
            UUID release,
            UUID flow,
            String node,
            Integer slot) {
        if (release == null && !idem.matches("[a-zA-Z0-9._-]{8,128}"))
            throw Fault.invalid("幂等键应为 8 至 128 个字符");
        String request = json.write(input);
        long wait = admission.lock(a);
        identities.fresh(a);
        var old =
                db.query(
                        """
                        select *,request=?::jsonb as same_input from cw_run
                        where project=? and client=? and actor=? and agent_key=? and idem_key=?
                        """,
                        (rs, n) -> {
                            if (rs.getTimestamp("forgotten_at") != null)
                                throw Fault.conflict("该幂等键对应的对话已清除");
                            if (!rs.getBoolean("same_input")) throw Fault.conflict("同一幂等键不能改变请求内容");
                            return map(rs, n);
                        },
                        request,
                        a.project(),
                        a.client(),
                        a.user(),
                        key,
                        idem);
        if (!old.isEmpty()) return require(a, old.getFirst().runId());

        // Replays still require read access, but do not need the model to remain enabled.
        var published = release(a, key, release, true);
        guard.check(a, input.message(), input.inputs());
        UUID trial = null;
        if (release == null) {
            var route = rollouts.choose(a, key, published.id());
            if (route != null) {
                trial = route.trial();
                if (!route.release().equals(published.id()))
                    published = release(a, key, route.release(), true);
            }
        }
        var purpose = Run.Purpose.resolve(idem);
        if (purpose == Run.Purpose.NORMAL || purpose == Run.Purpose.EVALUATION) {
            if (input.inputs() != null
                    && !published.spec().inputNames().containsAll(input.inputs().keySet()))
                throw Fault.invalid("包含应用版本未声明的参数");
            if (published.spec().studio() != null)
                published.spec().studio().validate(input.message(), input.inputs());
            var plan = published.spec().studio();
            if (plan != null && !plan.template().isEmpty())
                guard.check(a, plan.render(input.message(), input.inputs()), null);
            toolInputs.validateInputs(a, published.spec(), input.inputs());
        }
        var permit =
                published.spec().usesTools()
                        ? approvals.authorize(a, key, published, input, idem)
                        : ToolApprovalsPort.Binding.AUTOMATIC;
        UUID convo = input.conversationId();
        if (convo == null) {
            convo = UUID.randomUUID();
            db.update(
                    "insert into cw_conversation(id,project,client,actor,agent_key) values"
                            + " (?,?,?,?,?)",
                    convo,
                    a.project(),
                    a.client(),
                    a.user(),
                    key);
        } else if (!Boolean.TRUE.equals(
                db.queryForObject(
                        """
select exists(select 1 from cw_conversation c where id=? and project=? and client=? and actor=? and agent_key=? and not exists(select from cw_run r where r.conversation_id=c.id and (r.flow_id is not null or r.assessment)))
""",
                        Boolean.class,
                        convo,
                        a.project(),
                        a.client(),
                        a.user(),
                        key))) throw Fault.missing();
        UUID id = UUID.randomUUID();
        var rule = admission.admit(a, id, convo, false, wait);
        int count =
                db.update(
                        """
insert into cw_run(id,project,client,actor,agent_key,conversation_id,release_id,idem_key,request,status,due_at,auth_until,idle_seconds,flow_id,flow_node,flow_slot)
values(?,?,?,?,?,?,?,?,?::jsonb,'queued',clock_timestamp()+? * interval '1 second',?,?,?,?,?) on conflict do nothing
""",
                        id,
                        a.project(),
                        a.client(),
                        a.user(),
                        key,
                        convo,
                        published.id(),
                        idem,
                        request,
                        published.spec().timeoutSeconds(),
                        a.validUntil() == null ? null : Timestamp.from(a.validUntil()),
                        rule.idleSeconds(),
                        flow,
                        node,
                        slot);
        if (count != 1) throw Fault.conflict("当前会话已有任务执行中");
        permit.bind(id);
        if (a.channel() == io.cloudweave.identity.MemberProfile.Channel.DELEGATED) {
            // IAM binds the exact release once. Remote compensations are run-id specific.
            identities.bind(a, id, published.id());
        }
        if (purpose != Run.Purpose.NORMAL)
            db.update("update cw_run set assessment=true,memory_eligible=false where id=?", id);
        if (trial != null) db.update("update cw_run set trial=? where id=?", trial, id);
        if (flow != null)
            db.update(
                    "update cw_run r set due_at=least(r.due_at,w.due_at) from cw_flow w where"
                            + " r.id=? and w.id=r.flow_id",
                    id);
        return require(a, id);
    }

    public void stopChildren(UUID flow) {
        for (var id :
                db.queryForList(
                        "update cw_run set status='cancelled',finished_at=clock_timestamp() where"
                                + " flow_id=? and status in ('queued','running') returning id",
                        UUID.class,
                        flow)) append(id, "run.cancelled", Map.of());
    }

    // Empty arrays are non-null by schema. Skip SQL function setup only when there is nothing to
    // validate.
    private static final String VISIBLE =
            """
id=? and project=? and client=? and actor=? and forgotten_at is null
and case when citations='[]'::jsonb then true else cw_live_sources(project,citations) end
and case when context_sources='[]'::jsonb then true else cw_live_sources(project,context_sources) end
and case when flow_id is null then true else cw_flow_visible(flow_id) end
""";

    public interface EventBodies {
        void hydrate(UUID run, List<Run.Event> events);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EventBodies bodies;

    record Page(boolean terminal, List<Run.Event> events, ApiOutput.View output) {
        Page(boolean terminal, List<Run.Event> events) {
            this(terminal, events, null);
        }
    }

    private record Batch(String agent, UUID release, Page page) {}

    private record Authorized<T>(String agent, UUID release, T value) {}

    // A runtime read has no access to the Studio release body until ownership was checked.
    public interface ReleaseReader {
        CatalogPort.Published fetch(Actor actor, String key, UUID id, boolean admission);
    }

    private ReleaseReader releaseReader;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void releases(ReleaseReader reader) {
        this.releaseReader = reader;
    }

    private CatalogPort.Published release(Actor actor, String key, UUID id, boolean admission) {
        if (releaseReader != null) return releaseReader.fetch(actor, key, id, admission);
        return admission ? catalog.availableVersion(actor, key, id) : catalog.version(actor, key, id);
    }

    private <T> T read(
            Actor a, String select, UUID id, org.springframework.jdbc.core.RowMapper<T> map) {
        identities.fresh(a);
        var result =
                db
                        .query(
                                "select r.agent_key,r.release_id,"
                                        + select
                                        + " from (select * from cw_run where " + VISIBLE + ") r",
                                (rs, i) ->
                                        new Authorized<>(
                                                rs.getString(1),
                                                rs.getObject(2, UUID.class),
                                                map.mapRow(rs, i)),
                                id,
                                a.project(),
                                a.client(),
                                a.user())
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        release(a, result.agent(), result.release(), false);
        return result.value();
    }

    record StreamHead(boolean terminal, int lastSequence) {}

    StreamHead head(Actor a, UUID id) {
        return read(
                a,
                "r.status,r.seq",
                id,
                (row, n) -> new StreamHead(terminal(row.getString("status")), row.getInt("seq")));
    }

    private static boolean terminal(String status) {
        return !"queued".equals(status) && !"running".equals(status);
    }

    // Each read uses one snapshot for both status and events. Never carry a page over a wait.
    private static final String PAGE =
            """
            select r.status,r.agent_key,r.release_id,e.seq,e.kind,e.data
            from cw_run r left join lateral (
              select seq,kind,data from cw_event where run_id=r.id and seq>?
              order by seq limit 100
            ) e on true where
            """
                    + VISIBLE
                    + " order by e.seq";

    Page page(Actor a, UUID id, int cursor) {
        identities.fresh(a);
        var batch =
                db.query(
                        PAGE,
                        rs -> {
                            if (!rs.next()) throw Fault.missing();
                            var agent = rs.getString(2);
                            var release = rs.getObject(3, UUID.class);
                            boolean done = terminal(rs.getString(1));
                            var events = new ArrayList<Run.Event>();
                            do {
                                if (rs.getObject(4) != null)
                                    events.add(
                                            new Run.Event(
                                                    rs.getInt(4),
                                                    rs.getString(5),
                                                    rs.getString(6)));
                            } while (rs.next());
                            return new Batch(agent, release, new Page(done, events));
                        },
                        cursor,
                        id,
                        a.project(),
                        a.client(),
                        a.user());
        var spec = release(a, batch.agent(), batch.release(), false).spec();
        if (bodies != null) bodies.hydrate(id, batch.page().events());
        var view = spec.outputPolicy().forCaller(a);
        if (view.reasoning() == ApiOutput.Delivery.STREAM) {
            var events = batch.page().events();
            long deadline = thinking.deadline();
            for (int i = 0; i < events.size(); i++) {
                var event = events.get(i);
                if (ReasoningWindow.KIND.equals(event.kind()))
                    events.set(i, thinking.hydrate(id, event, deadline));
            }
        }
        return new Page(batch.page().terminal(), batch.page().events(), view);
    }

    // Only the two optional channels. Never collect answer deltas, prompts or studio diagnostics.
    List<Run.Event> summaryEvents(UUID id, boolean reasoning, boolean steps) {
        if (!reasoning && !steps) return List.of();
        return db.query(
                """
                select seq,kind,data from cw_event
                where run_id=? and ((? and kind='reasoning.delta')
                  or (? and kind in ('step.started','tool.returned','agent.dispatched')))
                order by seq
                """,
                (r, n) -> new Run.Event(r.getInt(1), r.getString(2), r.getString(3)),
                id,
                reasoning,
                steps);
    }

    LearningRuns.Learned learned(Actor actor, UUID id) {
        return read(actor, "r.status,r.learning_path", id, (row, n) -> {
            if (!"completed".equals(row.getString("status")) || row.getString("learning_path") == null)
                throw Fault.conflict("该任务没有学习路径");
            return new LearningRuns.Learned(row.getString("agent_key"),
                    row.getObject("release_id", UUID.class), row.getString("learning_path"));
        });
    }

    public Run require(Actor a, UUID id) {
        return read(
                a,
                "r.id,r.conversation_id,r.status,r.created_at,r.answer,r.citations,r.error",
                id,
                this::map);
    }

    private Run map(ResultSet rs, int n) throws SQLException {
        var failure = rs.getString("error");
        return new Run(
                rs.getObject("id", UUID.class),
                rs.getObject("conversation_id", UUID.class),
                rs.getString("agent_key"),
                rs.getObject("release_id", UUID.class),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getString("answer"),
                List.of(json.read(rs.getString("citations"), Run.Citation[].class)),
                failure == null ? null : json.read(failure, Fault.Problem.class));
    }

    @Transactional
    public Optional<Run.Task> claim() {
        return claim(io.cloudweave.cluster.NodeRoles.Lane.ALL);
    }

    @Transactional
    public Optional<Run.Task> claim(io.cloudweave.cluster.NodeRoles.Lane lane) {
        // Compatibility path for direct consumers. One outer transaction owns both steps.
        return prepare(lane, 15).filter(this::start).map(Preparation::running);
    }

    /**
     * While queued, progress_at is the database-clock expiry of a read-only preparation.
     * Successive leases have strictly increasing timestamps. Starting a run resets the
     * column to its ordinary last-progress meaning. Never reclaim a running job here.
     */
    public record Preparation(Run.Task task, Instant until) {
        Run.Task running() {
            var run = task.run();
            var live = new Run(run.runId(), run.conversationId(), run.agentKey(), run.releaseId(),
                    "running", run.createdAt(), run.answer(), run.citations(), run.error());
            return new Run.Task(live, task.project(), task.client(), task.user(), task.input(),
                    task.due(), task.authUntil(), task.purpose());
        }
    }

    @Transactional
    public Optional<Preparation> prepare(io.cloudweave.cluster.NodeRoles.Lane lane, int seconds) {
        if (seconds < 1 || seconds > 120)
            throw new IllegalArgumentException("Require 1 <= cw.worker-prepare-seconds <= 120");
        String predicate = switch (lane) {
            case ALL -> "";
            case ONLINE -> "and not assessment";
            case ASSESSMENT -> "and assessment";
        };
        return db.query("""
                update cw_run set progress_at=clock_timestamp()+? * interval '1 second' where id=(
                   select id from cw_run where status='queued' and due_at>clock_timestamp()
                     and (progress_at is null or progress_at<=clock_timestamp())
                     and (flow_id is null or cw_flow_active(flow_id))
                     %s order by created_at for update skip locked limit 1
                ) returning *
                """.formatted(predicate), (rs, n) -> {
                    var auth = rs.getTimestamp("auth_until");
                    var task = new Run.Task(map(rs, n), rs.getString("project"), rs.getString("client"),
                            rs.getString("actor"), json.read(rs.getString("request"), Run.Input.class),
                            rs.getTimestamp("due_at").toInstant(), auth == null ? null : auth.toInstant(),
                            Run.Purpose.resolve(rs.getString("idem_key")));
                    return new Preparation(task, rs.getTimestamp("progress_at").toInstant());
                }, seconds).stream().findFirst();
    }

    private static final String PREPARED = """
            where id=? and status='queued' and progress_at=? and progress_at>clock_timestamp()
              and due_at>clock_timestamp() and (flow_id is null or cw_flow_active(flow_id))
            """;

    /** The unique queued-to-running transition and its first event share a transaction. */
    @Transactional
    public boolean start(Preparation lease) {
        var id = lease.task().run().runId();
        int count = db.update("""
                update cw_run set status='running',assessment_claimed=assessment,
                    progress_at=clock_timestamp(),started_at=clock_timestamp()
                """ + PREPARED, id, Timestamp.from(lease.until()));
        if (count == 0) return false;
        append(id, "run.started", Map.of());
        return true;
    }

    /** A delayed identity or configuration failure must not terminate a replacement worker. */
    @Transactional
    public void failPreparation(Preparation lease, Fault.Problem problem) {
        var id = lease.task().run().runId();
        var locked = db.queryForList("select id from cw_run " + PREPARED + " for update",
                UUID.class, id, Timestamp.from(lease.until()));
        if (!locked.isEmpty()) fail(id, problem);
    }

    /** Tool resolves the committed request instead of trusting caller-supplied arguments or URLs. */
    @Override
    public ToolTask executing(UUID id) {
        record Fields(Map<String, String> inputs) {}
        return db.query("""
                        select project,client,actor,auth_until,agent_key,release_id,
                               jsonb_build_object('inputs',request->'inputs') as fields
                        from cw_run where id=? and status='running' and due_at>clock_timestamp()
                          and (flow_id is null or cw_flow_active(flow_id))
                          and (idle_seconds=0 or progress_at+idle_seconds*interval '1 second'>clock_timestamp())
                        """, (rs, n) -> new ToolTask(
                                rs.getString("project"), rs.getString("client"), rs.getString("actor"),
                                rs.getTimestamp("auth_until") == null ? null : rs.getTimestamp("auth_until").toInstant(),
                                rs.getString("agent_key"), rs.getObject("release_id", UUID.class),
                                json.read(rs.getString("fields"), Fields.class).inputs()), id)
                .stream().findFirst().orElseThrow(Fault::missing);
    }

    public List<Run.Event> events(UUID id, int after) {
        var result = db.query(
                "select seq,kind,data from cw_event where run_id=? and seq>? order by seq limit"
                        + " 100",
                (rs, n) -> new Run.Event(rs.getInt(1), rs.getString(2), rs.getString(3)),
                id,
                after);
        if (bodies != null) bodies.hydrate(id, result);
        return result;
    }

    // A single PostgreSQL statement locks the run, advances its sequence and writes the event.
    // State transitions already own the row. Streaming emissions must still win the live-run gate.
    private static final String ADVANCE =
            """
            update cw_run set seq=seq+1 where id=? returning id,seq
            """;
    private static final String ADVANCE_LIVE =
            """
update cw_run set seq=seq+1,progress_at=case when ? then clock_timestamp() else progress_at end
where id=? and status='running' and (flow_id is null or cw_flow_active(flow_id))
  and due_at>clock_timestamp()
  and (idle_seconds=0 or progress_at+idle_seconds*interval '1 second'>clock_timestamp())
returning id,seq
""";

    private static String insertEvent(String advance) {
        return "with advanced as ("
                + advance
                + """
                )
                insert into cw_event(run_id,seq,kind,data)
                select id,seq,kind,?::jsonb || jsonb_build_object('seq',seq,'runId',id,'type',kind)
                from advanced cross join (select ?::text as kind) event_type
                """;
    }

    private static final String APPEND = insertEvent(ADVANCE);
    private static final String EMIT = insertEvent(ADVANCE_LIVE);

    private void append(UUID id, String kind, Map<String, ?> values) {
        if (db.update(APPEND, id, json.write(values), kind) != 1)
            throw new IllegalStateException("事件写入时运行记录已失效");
        if (kind.equals("run.completed")
                || kind.equals("run.failed")
                || kind.equals("run.cancelled")) signals.onTerminal(id);
    }

    @Transactional
    public void emit(UUID id, String kind, Map<String, ?> data) {
        boolean reasoning = ReasoningWindow.KIND.equals(kind);
        if (reasoning) data = thinking.remember(id, data);
        boolean progress = reasoning || kind.equals("answer.delta") || kind.equals("step.started");
        if (db.update(EMIT, progress, id, json.write(data), kind) != 1)
            throw new Fault(409, "RUN_STOPPED", "执行已停止或超时");
    }

    @Transactional
    public void complete(UUID id, String answer, List<Run.Citation> citations) {
        complete(id, answer, citations, null);
    }

    @Transactional
    public void complete(UUID id, String text, List<Run.Citation> citations, List<String> path) {
        if (text == null || text.isBlank()) throw new Fault(502, "EMPTY_RESPONSE", "没有收到有效回答");
        var questions =
                db.queryForList(
                        """
update cw_run set status='completed',finished_at=clock_timestamp(),answer=?,citations=?::jsonb,worker_metrics=?::jsonb,learning_path=?
where id=? and status='running' and (flow_id is null or cw_flow_active(flow_id)) and due_at>clock_timestamp() and (idle_seconds=0 or progress_at+idle_seconds*interval '1 second'>clock_timestamp()) returning request->>'message'
""",
                        String.class,
                        text,
                        json.write(citations),
                        json.write(io.cloudweave.governance.RunProbe.snapshot()),
                        path == null ? null : String.join(",", path),
                        id);
        if (questions.isEmpty()) return;
        if (!io.cloudweave.context.MemoryGuard.eligible(questions.getFirst())
                || !io.cloudweave.context.MemoryGuard.eligible(text))
            db.update("update cw_run set memory_eligible=false where id=?", id);
        for (var c : citations) append(id, "citation.added", Map.of("citation", c));
        append(id, "run.completed", Map.of());
    }

    @Transactional
    public void fail(UUID id, Fault.Problem problem) {
        // Resolve timeout races under the same row lock used by completion and cancellation.
        var late =
                db.query(
                        """
select due_at<=clock_timestamp(), status='running' and idle_seconds>0 and progress_at+idle_seconds*interval '1 second'<=clock_timestamp() from cw_run
 where id=? and status in ('running','queued') for update
""",
                        (r, i) -> new boolean[] {r.getBoolean(1), r.getBoolean(2)},
                        id);
        if (late.isEmpty()) return;
        if (late.getFirst()[1]) problem = new Fault(504, "IDLE_TIMEOUT", "运行长时间无进展").problem();
        if (late.getFirst()[0] && !"TIMEOUT".equals(problem.code()))
            problem = new Fault(504, "TIMEOUT", "运行超时").problem();
        db.update(
                "update cw_run set status='failed',finished_at=clock_timestamp(),error=?::jsonb"
                        + " where id=?",
                json.write(problem),
                id);
        append(id, "run.failed", Map.of("error", problem));
    }

    @Transactional
    public void expireIdle() {
        var problem = new Fault(504, "IDLE_TIMEOUT", "运行长时间无进展").problem();
        var ids =
                db.queryForList(
                        """
update cw_run set status='failed',finished_at=clock_timestamp(),error=?::jsonb where id in (
select id from cw_run where status='running' and idle_seconds>0 and due_at>clock_timestamp()
and progress_at+idle_seconds*interval '1 second'<=clock_timestamp() limit 50 for update skip locked) returning id
""",
                        UUID.class,
                        json.write(problem));
        for (var id : ids) append(id, "run.failed", Map.of("error", problem));
    }

    public List<UUID> stopped(Set<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return db.queryForList(
                "select id from cw_run where id=any(?) and status in ('failed','cancelled')",
                UUID.class,
                (Object) ids.toArray(UUID[]::new));
    }

    public List<UUID> expired() {
        return db.queryForList(
                """
select id from cw_run where status in ('queued','running') and due_at<=clock_timestamp() limit 50
""",
                UUID.class);
    }

    @Transactional
    public Run cancel(Actor actor, UUID id) {
        require(actor, id);
        if (db.update(
                        "update cw_run set status='cancelled',finished_at=clock_timestamp() where"
                                + " id=? and status in ('queued','running')",
                        id)
                == 1) append(id, "run.cancelled", Map.of());
        return require(actor, id);
    }
}
