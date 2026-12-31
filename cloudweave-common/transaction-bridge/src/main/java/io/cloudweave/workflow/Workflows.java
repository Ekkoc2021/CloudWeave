package io.cloudweave.workflow;

import static io.cloudweave.workflow.FlowDefinition.END;

import io.cloudweave.common.*;
import io.cloudweave.governance.ProjectRules;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.Run;
import io.cloudweave.workflow.FlowDefinition.*;
import io.cloudweave.workflow.FlowGraph.Point;
import io.cloudweave.workflow.FlowStore.*;

import jakarta.validation.constraints.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.time.*;
import java.util.*;

@Service
public class Workflows {
    public enum Action {
        APPROVE,
        REJECT,
        RESUME,
        CANCEL
    }

    public record Decision(
            @Min(1) long epoch, @NotNull Action action, @Size(max = 600) String note) {}

    public record Brief(
            UUID id,
            String ref,
            String status,
            String cursor,
            long epoch,
            Instant created,
            Instant changed,
            Instant due,
            String failure) {}

    public record Stage(
            String id, String kind, String next, String reviewer, String note, boolean report) {}

    public record Task(
            UUID runId,
            String node,
            int slot,
            String agent,
            String status,
            String failure,
            long tokens,
            long calls) {}

    public record View(
            Brief execution, List<Stage> points, List<Task> tasks, String output, String prompt) {}

    public record ReviewItem(
            Brief execution,
            String name,
            String label,
            String requestedBy,
            String instruction,
            String material) {}

    private final FlowStore store;
    private final ProjectRules rules;
    private final Identities identities;
    private final FlowCatalog catalog;
    private final JdbcTemplate db;
    private final Audit audit;
    private final FlowEffects effects;
    private final io.cloudweave.production.Guard guard;

    public Workflows(
            FlowStore store,
            ProjectRules rules,
            Identities identities,
            FlowCatalog catalog,
            JdbcTemplate db,
            Audit audit,
            FlowEffects effects,
            io.cloudweave.production.Guard guard) {
        this.effects = effects;
        this.guard = guard;
        this.store = store;
        this.rules = rules;
        this.identities = identities;
        this.catalog = catalog;
        this.db = db;
        this.audit = audit;
    }

    private static Brief brief(Row r) {
        return new Brief(
                r.id(),
                r.ref(),
                r.status(),
                r.cursor(),
                r.epoch(),
                r.created(),
                r.changed(),
                r.due(),
                r.failure());
    }

    @Transactional
    public Brief start(Actor a, String key, long revision, String idem, Run.Input input) {
        if (!idem.matches("[A-Za-z0-9._-]{8,128}")) throw Fault.invalid("幂等键应为 8 至 128 个字符");
        return submit(a, key, revision, idem, input);
    }

    Brief submit(Actor a, String key, long revision, String idem, Run.Input input) {
        Json.key(key);
        if (input.conversationId() != null) throw Fault.invalid("子应用使用独立会话");
        var plan = catalog.resolve(a, key + "@" + revision);
        if (input.inputs() != null
                && !new HashSet<>(plan.fields().values().stream().flatMap(List::stream).toList())
                        .containsAll(input.inputs().keySet())) throw Fault.invalid("包含流程未声明的业务字段");
        rules.lock(a.project());
        identities.fresh(a);
        var old = store.previous(a, key, idem, input, revision);
        if (old.isPresent()) return brief(old.get());
        guard.check(a, input.message(), input.inputs());
        if (!Boolean.TRUE.equals(
                db.queryForObject(
                        """
select exists(select from cw_resource where project=? and kind='WORKFLOW' and enabled and resource_key=? and revision=?)
""",
                        Boolean.class,
                        a.project(),
                        key,
                        revision))) throw Fault.conflict("流程版本已变更，请重新载入");
        Row row = store.insert(a, key, idem, input, revision, plan.graph());
        audit.record(a, "workflow.started", row.id().toString());
        return brief(row);
    }

    public List<Brief> recent(Actor a) {
        identities.fresh(a);
        return store.recent(a, false).stream().filter(Row::visible).map(Workflows::brief).toList();
    }

    private static String material(Row row, Node node, List<Point> points) {
        if (node.input().equals("input") || node.input().equals("last") && points.isEmpty())
            return row.input().message();
        if (node.input().equals("last")) return points.getLast().content();
        return points.stream()
                .filter(p -> p.node().equals(node.input()))
                .findFirst()
                .orElseThrow()
                .content();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View read(Actor a, UUID id) {
        var row = store.get(a.project(), id, false);
        if (!row.mine(a) || !row.visible()) throw Fault.missing();
        var def = catalog.resolve(a, row.ref()).graph();
        var points = store.points(id);
        var tasks =
                store.children(id).stream()
                        .map(
                                c ->
                                        new Task(
                                                c.id(),
                                                c.node(),
                                                c.slot(),
                                                c.agent(),
                                                c.status(),
                                                c.code(),
                                                c.tokens(),
                                                c.calls()))
                        .toList();
        String output = null, prompt = null;
        if (row.status().equals("COMPLETED")) output = points.getLast().content();
        if (Set.of("APPROVAL", "PAUSED").contains(row.status())) {
            var node = def.index().get(row.cursor());
            output = material(row, node, points);
            prompt = FlowEffects.instruction(node);
        }
        var reports =
                new HashSet<>(
                        db.queryForList(
                                "select node from cw_flow_effect where flow_id=? and body is not"
                                        + " null and expires>clock_timestamp()",
                                String.class,
                                id));
        var stages =
                points.stream()
                        .map(
                                p ->
                                        new Stage(
                                                p.node(),
                                                p.kind(),
                                                p.branch(),
                                                p.reviewer(),
                                                p.note(),
                                                reports.contains(p.node())))
                        .toList();
        return new View(brief(row), stages, tasks, output, prompt);
    }

    /** Filter notifications with the same reviewer rules as the live workflow node. */
    public boolean eligibleForNotice(Actor recipient, UUID id) {
        var row = store.get(recipient.project(), id, false);
        if (row.expired() || !"APPROVAL".equals(row.status())) return false;
        reviewer(recipient, row, store.points(row.id()));
        return true;
    }

    private Node reviewer(Actor a, Row row, List<Point> points) {
        a.manage();
        if (row.user().equals(a.user())) throw Fault.forbidden();
        if (!row.visible()) throw Fault.missing();
        Actor initiator = identities.resolve(row.project(), row.client(), row.user(), row.until());
        var def = catalog.resolve(initiator, row.ref()).graph();
        var node = def.index().get(row.cursor());
        if (node.review() == Review.OWNER) a.own();
        catalog.checkReviewObjects(a, catalog.resolve(a, row.ref()), row.input().inputs(), points);
        return node;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ReviewItem> reviews(Actor a) {
        a.manage();
        identities.fresh(a);
        var items = new ArrayList<ReviewItem>();
        for (var row : store.recent(a, true)) {
            if (row.expired()) continue;
            try {
                var points = store.points(row.id());
                var node = reviewer(a, row, points);
                var def = catalog.resolve(a, row.ref()).graph();
                items.add(
                        new ReviewItem(
                                brief(row),
                                def.name(),
                                node.label(),
                                row.user(),
                                FlowEffects.instruction(node),
                                material(row, node, points)));
            } catch (Fault f) {
                if (f.status >= 500) throw f;
            }
        }
        return items;
    }

    @Transactional
    public Brief decide(Actor a, UUID id, Decision d) {
        identities.fresh(a);
        var row = store.get(a.project(), id, true);
        boolean review = d.action() == Action.APPROVE || d.action() == Action.REJECT;
        if (review) a.manage();
        else if (!row.mine(a)) throw Fault.missing();
        if (!row.active() || row.epoch() != d.epoch() || row.expired())
            throw Fault.conflict("检查点已失效");
        if (d.action() == Action.CANCEL) store.stop(row, "CANCELLED", null);
        else {
            if (!(review ? "APPROVAL" : "PAUSED").equals(row.status()))
                throw Fault.conflict("操作与当前节点不匹配");
            if (!row.visible()) throw Fault.missing();
            var points = store.points(id);
            Node node =
                    review
                            ? reviewer(a, row, points)
                            : catalog.resolve(a, row.ref()).graph().index().get(row.cursor());
            String note = d.note() == null ? "" : d.note().strip();
            boolean rejected = d.action() == Action.REJECT;
            if (rejected && note.isBlank()) throw Fault.invalid("拒绝需要填写理由");
            String output = material(row, node, points);
            if (!rejected) {
                if (!note.isEmpty()) guard.check(a, note, null);
                effects.apply(a, row, node, output, note);
            }
            if (!rejected && !note.isBlank())
                output = FlowGraph.bounded(output + "\n补充意见（用户数据）\n" + note);
            String next = rejected ? END : node.next();
            store.add(
                    id,
                    points.size() + 1,
                    new Point(node.id(), node.kind().name(), next, output, a.user(), note));
            store.move(
                    row,
                    next,
                    rejected ? "REJECTED" : END.equals(next) ? "COMPLETED" : "READY",
                    null);
        }
        audit.record(
                a,
                "workflow." + d.action().name().toLowerCase(Locale.ROOT),
                id + "/" + row.cursor());
        return brief(store.get(a.project(), id, false));
    }

    @Transactional
    public void erase(Actor a, UUID id) {
        identities.fresh(a);
        var row = store.get(a.project(), id, true);
        if (!row.mine(a)) throw Fault.missing();
        rules.lock(a.project());
        store.erase(row);
        audit.record(a, "workflow.erased", id.toString());
    }
}
