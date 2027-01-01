package io.cloudweave.workflow;

import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.*;
import io.cloudweave.workflow.FlowGraph.Point;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import io.cloudweave.governance.UsageData;
import java.sql.*;
import java.time.*;
import java.util.*;

@Repository
public class FlowStore {
    static final String ACTIVE = "('READY','RUNNING','APPROVAL','PAUSED')";

    record Row(
            UUID id,
            String project,
            String client,
            String user,
            Instant until,
            String key,
            long revision,
            Run.Input input,
            String cursor,
            String status,
            long epoch,
            String failure,
            Instant created,
            Instant changed,
            Instant due,
            boolean visible,
            boolean expired) {
        String ref() {
            return key + "@" + revision;
        }

        boolean mine(Actor a) {
            return project.equals(a.project())
                    && client.equals(a.client())
                    && user.equals(a.user());
        }

        boolean active() {
            return Set.of("READY", "RUNNING", "APPROVAL", "PAUSED").contains(status);
        }
    }

    record Child(
            UUID id,
            String node,
            int slot,
            String agent,
            String status,
            String code,
            String answer,
            long tokens,
            long calls) {}

    private final JdbcTemplate db;
    private final Json json;
    private final RunStore runs;
    private final UsageData usage;
    private final io.cloudweave.production.Guard guard;

    public FlowStore(
            JdbcTemplate db, Json json, RunStore runs, io.cloudweave.production.Guard guard, UsageData usage) {
        this.usage = usage;
        this.guard = guard;
        this.db = db;
        this.json = json;
        this.runs = runs;
    }

    private Row row(ResultSet r, int i) throws SQLException {
        var until = r.getTimestamp("auth_until");
        return new Row(
                r.getObject("id", UUID.class),
                r.getString("project"),
                r.getString("client"),
                r.getString("actor"),
                until == null ? null : until.toInstant(),
                r.getString("flow_key"),
                r.getLong("revision"),
                r.getTimestamp("erased_at") == null
                        ? json.read(r.getString("payload"), Run.Input.class)
                        : null,
                r.getString("cursor_key"),
                r.getString("status"),
                r.getLong("epoch"),
                r.getString("failure"),
                r.getTimestamp("created_at").toInstant(),
                r.getTimestamp("changed_at").toInstant(),
                r.getTimestamp("effective_due").toInstant(),
                r.getBoolean("visible"),
                r.getBoolean("expired"));
    }

    private static final String SELECT =
            "select w.*,least(w.due_at,w.approval_until)"
                    + " effective_due,least(w.due_at,w.approval_until)<=clock_timestamp() expired,"
                    + " cw_flow_visible(w.id) visible from cw_flow w where ";

    Row get(String project, UUID id, boolean lock) {
        return db
                .query(
                        SELECT
                                + "w.project=? and w.id=? and w.erased_at is null"
                                + (lock ? " for no key update" : ""),
                        this::row,
                        project,
                        id)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    Optional<Row> next() {
        return db
                .query(
                        SELECT
                                + """
(status='READY' or (status='RUNNING' and not exists(
select from cw_run r where r.flow_id=w.id and r.status in ('queued','running')))
or (status in ('RUNNING','APPROVAL','PAUSED') and (least(due_at,approval_until)<=clock_timestamp() or auth_until<=clock_timestamp()
or not cw_flow_visible(w.id) or not exists(select from cw_flow_access m where m.project=w.project and m.flow_key=w.flow_key and m.enabled))))
and erased_at is null order by changed_at limit 1 for no key update skip locked
""",
                        this::row)
                .stream()
                .findFirst();
    }

    List<Row> recent(Actor a, boolean review) {
        String where =
                review ? "project=? and status='APPROVAL'" : "project=? and client=? and actor=?";
        Object[] args =
                review
                        ? new Object[] {a.project()}
                        : new Object[] {a.project(), a.client(), a.user()};
        return db.query(
                SELECT
                        + where
                        + " and erased_at is null order by changed_at desc limit "
                        + (review ? 128 : 100),
                this::row,
                args);
    }

    Optional<Row> previous(Actor a, String key, String idem, Run.Input input, long version) {
        var old =
                db
                        .query(
                                SELECT
                                        + "project=? and client=? and actor=? and flow_key=? and"
                                        + " idem=?",
                                this::row,
                                a.project(),
                                a.client(),
                                a.user(),
                                key,
                                idem)
                        .stream()
                        .findFirst();
        if (old.isPresent() && (!input.equals(old.get().input) || old.get().revision != version))
            throw Fault.conflict("幂等键对应不同版本、输入或已清除记录");
        return old;
    }

    Row insert(
            Actor a, String key, String idem, Run.Input input, long revision, FlowDefinition def) {
        var count =
                db.queryForMap(
                        "select count(*) total,count(*) filter(where actor=?) personal from cw_flow"
                                + " where project=? and status in "
                                + ACTIVE,
                        a.user(),
                        a.project());
        if (((Number) count.get("total")).intValue() >= 128
                || ((Number) count.get("personal")).intValue() >= 32)
            throw new Fault(429, "FLOW_LIMIT", "未完成的流程过多");
        var id = UUID.randomUUID();
        db.update(
                """
insert into cw_flow(id,project,client,actor,auth_until,flow_key,revision,idem,payload,cursor_key,status,due_at)
values(?,?,?,?,?,?,?,?,?::jsonb,?,'READY',clock_timestamp()+?*interval '1 second')
""",
                id,
                a.project(),
                a.client(),
                a.user(),
                a.validUntil() == null ? null : Timestamp.from(a.validUntil()),
                key,
                revision,
                idem,
                json.write(input),
                def.entry(),
                def.timeoutSeconds());
        return get(a.project(), id, false);
    }

    List<Point> points(UUID id) {
        return db.query(
                "select node,kind,branch,content,reviewer,note from cw_flow_point where flow_id=?"
                        + " order by seq",
                (r, i) ->
                        new Point(
                                r.getString(1),
                                r.getString(2),
                                r.getString(3),
                                r.getString(4),
                                r.getString(5),
                                r.getString(6)),
                id);
    }

    List<Child> children(UUID id) {
        record Scoped(String project, Child child) {}
        var children = db.query("""
                select project,id,flow_node,flow_slot,agent_key,status,error->>'code',answer
                from cw_run where flow_id=? order by flow_node,flow_slot
                """, (r,i) -> new Scoped(r.getString(1), new Child(r.getObject(2, UUID.class),
                        r.getString(3), r.getInt(4), r.getString(5), r.getString(6), r.getString(7),
                        r.getString(8), 0, 0)), id);
        if (children.isEmpty()) return List.of();
        String project = children.getFirst().project();
        var results = new java.util.ArrayList<Child>();
        for (int offset = 0; offset < children.size(); offset += UsageData.MAX_BATCH) {
            var page = children.subList(offset, Math.min(children.size(), offset + UsageData.MAX_BATCH));
            var ids = new java.util.LinkedHashSet<UUID>();
            for (var row : page) {
                if (!row.project().equals(project)) throw new IllegalStateException("Workflow project mismatch");
                ids.add(row.child().id());
            }
            var totals = usage.totals(new UsageData.Batch(project, ids)).bills();
            for (var row : page) {
                var c = row.child();
                var bill = totals.getOrDefault(c.id(), UsageData.Bill.EMPTY);
                results.add(new Child(c.id(), c.node(), c.slot(), c.agent(), c.status(), c.code(), c.answer(),
                        bill.tokens(), bill.calls()));
            }
        }
        return results;
    }

    void add(UUID id, int seq, Point p) {
        db.update(
                """
insert into cw_flow_point(flow_id,seq,node,kind,branch,content,reviewer,note) values(?,?,?,?,?,?,?,?)
""",
                id,
                seq,
                p.node(),
                p.kind(),
                p.branch(),
                p.content(),
                p.reviewer(),
                p.note());
    }

    void move(Row row, String next, String status, String code) {
        int n =
                db.update(
                        "update cw_flow set"
                            + " cursor_key=?,status=?,failure=?,epoch=epoch+1,changed_at=clock_timestamp(),approval_until=null"
                            + " where id=? and epoch=? and status in "
                                + ACTIVE
                                + (Set.of("EXPIRED", "CANCELLED", "FAILED").contains(status)
                                        ? ""
                                        : " and least(due_at,approval_until)>clock_timestamp()"),
                        next,
                        status,
                        code,
                        row.id,
                        row.epoch);
        if (n != 1) throw Fault.conflict("流程已经推进，请刷新");
    }

    void limitApproval(Row row) {
        var seconds = guard.current(row.project()).config().approvalSeconds();
        db.update(
                "update cw_flow set approval_until=clock_timestamp()+?*interval '1 second' where"
                        + " id=? and status='APPROVAL'",
                seconds,
                row.id());
    }

    void stop(Row row, String status, String code) {
        move(row, row.cursor, status, code);
        runs.stopChildren(row.id);
    }

    void erase(Row row) {
        if (row.active()) throw Fault.conflict("请先终止流程");
        // Archive and erasure both lock the parent run before any child event.
        db.update(
                """
update cw_run set forgotten_at=clock_timestamp(),request='{}',answer=null,citations='[]',context_sources='[]',
error=null,context_trace=null,memory_eligible=false where flow_id=?
""",
                row.id);
        db.update(
                "delete from cw_event where run_id in (select id from cw_run where flow_id=?)",
                row.id);
        db.update("update cw_flow_point set content=null,note=null where flow_id=?", row.id);
        db.update("update cw_flow_effect set body=null where flow_id=?", row.id);
        db.update("update cw_flow set payload='{}',erased_at=clock_timestamp() where id=?", row.id);
    }
}
