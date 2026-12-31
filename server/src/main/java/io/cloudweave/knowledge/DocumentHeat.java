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

/** Aggregate authorized returns by source/hour, never by raw question or person. */
@Service
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.INGEST)
public class DocumentHeat {
    record Plan(
            @NotBlank @Size(max = 80) String cron,
            @Min(1) @Max(168) int hours,
            @Min(1) @Max(100) int topN,
            @Min(0) @Max(480) int previewChars,
            @Min(0) @Max(480) Integer summaryChars) {
        Timestamp next() {
            try {
                var next = CronExpression.parse(cron).next(ZonedDateTime.now(ZoneOffset.UTC));
                if (next == null) throw Fault.invalid("刷新计划无下次执行时间");
                return Timestamp.from(next.toInstant());
            } catch (IllegalArgumentException invalid) {
                throw Fault.invalid("请输入 UTC 六段 Cron");
            }
        }
    }

    record Change(
            @PositiveOrZero long expectedRevision, boolean enabled, @NotNull @Valid Plan config) {}

    record View(
            String kb,
            long revision,
            boolean enabled,
            Plan config,
            Instant refreshedAt,
            Instant dueAt) {}

    private final JdbcTemplate db;
    private final Json json;
    private final Audit audit;
    private final Drain drain;
    private final boolean worker;

    DocumentHeat(
            JdbcTemplate db,
            Json json,
            Audit audit,
            Drain drain,
            @Value("${cw.worker-enabled:true}") boolean worker) {
        this.db = db;
        this.json = json;
        this.audit = audit;
        this.drain = drain;
        this.worker = worker;
    }

    @Transactional
    public void record(Actor actor, List<Knowledge.Source> items) {
        if (items.isEmpty()) return;
        // Lock active chunks against withdrawal and the policy against disable, in stable key
        // order.
        db.update(
                """
                with returned as (
                select c.project,c.kb,c.id from cw_chunk c join cw_heat h using(project,kb)
                where c.active and h.enabled and c.project=? and c.id in
                (select v::uuid from jsonb_array_elements_text(?::jsonb) v)
                order by c.kb,c.id for share of c,h
                )
                insert into cw_heat_hour(project,kb,source,bucket,hits)
                select project,kb,id,date_trunc('hour',statement_timestamp()),1 from returned
                on conflict(project,kb,source,bucket) do update set hits=cw_heat_hour.hits+1
                """,
                actor.project(),
                json.write(items.stream().map(Knowledge.Source::sourceId).toList()));
    }

    List<View> plans(Actor a) {
        a.manage();
        return db.query(
                "select * from cw_heat where project=? order by kb",
                (r, i) ->
                        new View(
                                r.getString("kb"),
                                r.getLong("revision"),
                                r.getBoolean("enabled"),
                                json.read(r.getString("config"), Plan.class),
                                r.getObject("refreshed_at", OffsetDateTime.class) == null
                                        ? null
                                        : r.getTimestamp("refreshed_at").toInstant(),
                                r.getTimestamp("due_at") == null
                                        ? null
                                        : r.getTimestamp("due_at").toInstant()),
                a.project());
    }

    @Transactional
    public void configure(Actor a, String kb, Change change) {
        a.manage();
        Json.key(kb);
        var next = change.config.next();
        if (db.queryForList(
                        "select kb from cw_kb where project=? and kb=? for share",
                        String.class,
                        a.project(),
                        kb)
                .isEmpty()) throw Fault.missing();
        int count =
                change.expectedRevision == 0
                        ? db.update(
                                """
insert into cw_heat(project,kb,enabled,revision,config,due_at) values(?,?,?,1,?::jsonb,?) on conflict do nothing
""",
                                a.project(),
                                kb,
                                change.enabled,
                                json.write(change.config),
                                change.enabled ? next : null)
                        : db.update(
                                """
update cw_heat set enabled=?,config=?::jsonb,due_at=?,refreshed_at=null,revision=revision+1
where project=? and kb=? and revision=?
""",
                                change.enabled,
                                json.write(change.config),
                                change.enabled ? next : null,
                                a.project(),
                                kb,
                                change.expectedRevision);
        if (count != 1) throw Fault.conflict("热区版本已变化");
        clear(a.project(), kb);
        if (!change.enabled)
            db.update("delete from cw_heat_hour where project=? and kb=?", a.project(), kb);
        audit.record(a, "heat.changed", kb + "/" + change.enabled);
    }

    private void clear(String project, String kb) {
        db.update("delete from cw_hot where project=? and kb=?", project, kb);
    }

    @Transactional
    public void refresh(Actor a, String kb) {
        a.manage();
        var config =
                db
                        .queryForList(
                                "select config from cw_heat where project=? and kb=? and enabled"
                                        + " for update",
                                String.class,
                                a.project(),
                                kb)
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        refresh(a.project(), kb, json.read(config, Plan.class));
        audit.record(a, "heat.refreshed", kb);
    }

    @Scheduled(fixedDelay = 3000)
    @Transactional
    public void tick() {
        if (!worker || !drain.accepting()) return;
        for (var r :
                db.queryForList(
                        "select project,kb,config from cw_heat where enabled and due_at<=now()"
                                + " order by due_at limit 4 for update skip locked"))
            refresh(
                    (String) r.get("project"),
                    (String) r.get("kb"),
                    json.read(r.get("config").toString(), Plan.class));
    }

    private void refresh(String project, String kb, Plan plan) {
        clear(project, kb);
        db.update(
                "delete from cw_heat_hour where project=? and kb=? and"
                        + " bucket<date_trunc('hour',now())-interval '167 hours'",
                project,
                kb);
        db.update(
                """
insert into cw_hot(project,kb,source,hits,preview,source_revision)
select t.project,t.kb,t.source,t.hits,nullif(left(c.content,?),''),c.revision from (
select project,kb,source,sum(hits) hits from cw_heat_hour
where project=? and kb=? and bucket>=date_trunc('hour',now())-?*interval '1 hour'
group by project,kb,source order by hits desc,source limit ?
) t join cw_chunk c on c.id=t.source and c.active and c.project=t.project and c.kb=t.kb for share of c
""",
                plan.previewChars,
                project,
                kb,
                plan.hours - 1,
                plan.topN);
        if (plan.summaryChars() != null && plan.summaryChars() > 0)
            summarize(project, kb, plan.summaryChars());
        db.update(
                "update cw_heat set refreshed_at=clock_timestamp(),due_at=? where project=? and"
                        + " kb=?",
                plan.next(),
                project,
                kb);
    }

    private void summarize(String project, String kb, int cap) {
        var batch =
                db.query(
                        """
select h.source,c.content from cw_hot h join cw_chunk c
on h.project=c.project and h.kb=c.kb and h.source=c.id and h.source_revision=c.revision
where h.project=? and h.kb=? and c.active
""",
                        (r, i) ->
                                new Object[] {
                                    HotSummary.extract(r.getString(2), cap),
                                    project,
                                    kb,
                                    r.getObject(1)
                                },
                        project,
                        kb);
        if (!batch.isEmpty())
            db.batchUpdate(
                    "update cw_hot set summary=? where project=? and kb=? and source=?", batch);
    }

    List<Map<String, Object>> list(Actor a, String kb) {
        a.manage();
        return db.queryForList(
                """
select h.source,c.title,c.document_key,c.revision,c.locator,h.preview,h.hits,
case when h.source_revision=c.revision and position(h.summary in c.content)>0 then h.summary end summary
from cw_hot h join cw_chunk c on h.source=c.id and h.kb=c.kb and h.project=c.project
join cw_heat p on p.project=h.project and p.kb=h.kb
where h.project=? and h.kb=? and p.enabled and c.active order by hits desc,source
""",
                a.project(),
                kb);
    }
}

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
