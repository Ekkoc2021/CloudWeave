package io.cloudweave.workflow;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.Run;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * UTC, minute precision, one outstanding execution. A missed interval is coalesced, never replayed
 * in bulk.
 */
@RestController
@RequestMapping("/admin/workflow-schedules")
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.WORKFLOW)
public class FlowSchedules {
    public record Change(
            @PositiveOrZero long expectedVersion,
            @NotNull Boolean enabled,
            @NotBlank String ref,
            @NotBlank @Size(max = 120) String cron,
            @Valid @NotNull Run.Input input) {}

    private record Due(
            String project,
            String key,
            long version,
            String client,
            String actor,
            Instant until,
            String ref,
            String cron,
            Run.Input input,
            Instant slot,
            boolean active) {}

    private final FlowCatalog catalog;
    private final Workflows flows;
    private final Identities identities;
    private final JdbcTemplate db;
    private final Audit audit;
    private final Json json;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final io.cloudweave.production.Drain drain;

    public FlowSchedules(
            FlowCatalog catalog,
            Workflows flows,
            Identities identities,
            JdbcTemplate db,
            Audit audit,
            Json json,
            TransactionTemplate tx,
            io.cloudweave.production.Drain drain,
            @Value("${cw.worker-enabled:true}") boolean enabled) {
        this.catalog = catalog;
        this.flows = flows;
        this.identities = identities;
        this.db = db;
        this.audit = audit;
        this.json = json;
        this.tx = tx;
        this.enabled = enabled;
        this.drain = drain;
    }

    static Instant next(String cron, Instant time) {
        try {
            if (!cron.startsWith("0 ")) throw Fault.invalid("请使用 UTC 六字段 Cron，秒字段固定为 0");
            var next = CronExpression.parse(cron).next(time.atZone(ZoneOffset.UTC));
            if (next == null) throw Fault.invalid("Cron 无下次触发时间");
            return next.toInstant();
        } catch (IllegalArgumentException ex) {
            throw Fault.invalid("无效 Cron 表达式");
        }
    }

    @GetMapping
    List<Map<String, Object>> list(@Caller Actor a) {
        a.own();
        identities.fresh(a);
        return db.queryForList(
                "select job_key,version,enabled,flow_ref,cron_expr,next_at,last_run,last_result"
                        + " from cw_flow_schedule where project=? order by job_key",
                a.project());
    }

    @PutMapping("/{key}")
    @Transactional
    public Map<String, Object> save(
            @Caller Actor a, @PathVariable String key, @RequestBody @Valid Change c) {
        a.own();
        identities.fresh(a);
        Json.key(key);
        if (c.input().conversationId() != null) throw Fault.invalid("定时流程使用独立会话");
        var plan = catalog.resolve(a, c.ref());
        if (!Boolean.TRUE.equals(
                db.queryForObject(
                        """
select exists(select from cw_resource where project=? and kind='WORKFLOW' and enabled
and resource_key||'@'||revision=?)
""",
                        Boolean.class,
                        a.project(),
                        c.ref()))) throw Fault.conflict("定时任务需绑定当前工作流版本");
        if (c.input().inputs() != null
                && !plan.fields().values().stream()
                        .flatMap(List::stream)
                        .toList()
                        .containsAll(c.input().inputs().keySet()))
            throw Fault.invalid("包含流程未声明的参数");
        var at = Timestamp.from(next(c.cron(), Instant.now()));
        Timestamp until = a.validUntil() == null ? null : Timestamp.from(a.validUntil());
        int n =
                c.expectedVersion() == 0
                        ? db.update(
                                """
insert into cw_flow_schedule(project,job_key,version,enabled,client,actor,auth_until,flow_ref,cron_expr,payload,next_at)
values(?,?,1,?,?,?,?,?,?,?::jsonb,?) on conflict do nothing
""",
                                a.project(),
                                key,
                                c.enabled(),
                                a.client(),
                                a.user(),
                                until,
                                c.ref(),
                                c.cron(),
                                c.enabled() ? json.write(c.input()) : "{}",
                                at)
                        : db.update(
                                """
update cw_flow_schedule set version=version+1,enabled=?,client=?,actor=?,auth_until=?,flow_ref=?,cron_expr=?,payload=?::jsonb,next_at=?,last_result=null
where project=? and job_key=? and version=?
""",
                                c.enabled(),
                                a.client(),
                                a.user(),
                                until,
                                c.ref(),
                                c.cron(),
                                c.enabled() ? json.write(c.input()) : "{}",
                                at,
                                a.project(),
                                key,
                                c.expectedVersion());
        if (n != 1) throw Fault.conflict("调度版本已变化");
        audit.record(a, "schedule.saved", key);
        return Map.of("version", c.expectedVersion() + 1, "nextAt", at.toInstant());
    }

    @DeleteMapping("/{key}")
    @Transactional
    public Map<String, Object> disable(
            @Caller Actor a, @PathVariable String key, @RequestParam long version) {
        a.own();
        identities.fresh(a);
        if (db.update(
                        "update cw_flow_schedule set"
                                + " enabled=false,next_at=null,payload='{}',version=version+1 where"
                                + " project=? and job_key=? and version=?",
                        a.project(),
                        key,
                        version)
                != 1) throw Fault.conflict("调度版本已变化");
        audit.record(a, "schedule.disabled", key);
        return Map.of("version", version + 1);
    }

    @Scheduled(fixedDelayString = "${cw.schedule-poll-ms:1500}")
    public void tick() {
        if (!enabled || !drain.accepting()) return;
        var current = new AtomicReference<Due>();
        try {
            tx.executeWithoutResult(
                    status -> {
                        var due =
                                db
                                        .query(
                                                """
select j.*,exists(select from cw_flow w where w.id=j.last_run and w.status in ('READY','RUNNING','PAUSED','APPROVAL')) busy
from cw_flow_schedule j where enabled and next_at<=clock_timestamp() order by next_at limit 1 for update skip locked
""",
                                                (r, i) ->
                                                        new Due(
                                                                r.getString("project"),
                                                                r.getString("job_key"),
                                                                r.getLong("version"),
                                                                r.getString("client"),
                                                                r.getString("actor"),
                                                                r.getTimestamp("auth_until") == null
                                                                        ? null
                                                                        : r.getTimestamp(
                                                                                        "auth_until")
                                                                                .toInstant(),
                                                                r.getString("flow_ref"),
                                                                r.getString("cron_expr"),
                                                                json.read(
                                                                        r.getString("payload"),
                                                                        Run.Input.class),
                                                                r.getTimestamp("next_at")
                                                                        .toInstant(),
                                                                r.getBoolean("busy")))
                                        .stream()
                                        .findFirst();
                        if (due.isEmpty()) return;
                        var d = due.get();
                        current.set(d);
                        var actor = identities.resolve(d.project, d.client, d.actor, d.until);
                        actor.own();
                        UUID id = null;
                        if (!d.active) {
                            var ref = d.ref.split("@");
                            id =
                                    flows.submit(
                                                    actor,
                                                    ref[0],
                                                    Long.parseLong(ref[1]),
                                                    "cron:"
                                                            + d.key
                                                            + ":"
                                                            + d.version
                                                            + ":"
                                                            + d.slot.getEpochSecond(),
                                                    d.input)
                                            .id();
                        }
                        db.update(
                                """
update cw_flow_schedule set last_run=coalesce(?,last_run),last_result=?,next_at=? where project=? and job_key=?
""",
                                id,
                                d.active ? "SKIP_ACTIVE" : "STARTED",
                                Timestamp.from(next(d.cron, Instant.now())),
                                d.project,
                                d.key);
                    });
        } catch (Fault f) {
            var d = current.get();
            if (d == null) throw f;
            db.update(
                    "update cw_flow_schedule set enabled=false,last_result=?,next_at=null where"
                            + " project=? and job_key=? and version=? and next_at=?",
                    f.code,
                    d.project,
                    d.key,
                    d.version,
                    Timestamp.from(d.slot));
        }
    }
}
