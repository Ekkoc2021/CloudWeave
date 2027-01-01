package io.cloudweave.workflow;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class FlowCatalog implements FlowCatalogPort {

    public record Entry(String key, long revision, String name, Set<String> inputs) {}

    public record Change(
            @PositiveOrZero long expectedRevision,
            @NotNull Boolean enabled,
            @NotNull @Valid FlowDefinition config) {}

    private final Registry registry;
    private final Catalog apps;
    private final JdbcTemplate db;
    private final org.springframework.context.ApplicationEventPublisher events;
    private final FlowChecks graph;
    private final Identities identities;
    private final TicketDestination tickets;
    private final ToolInputContract tools;

    public FlowCatalog(
            Registry registry,
            Catalog apps,
            JdbcTemplate db,
            org.springframework.context.ApplicationEventPublisher events,
            FlowChecks graph,
            Identities identities,
            ToolInputContract tools,
            TicketDestination tickets) {
        this.tickets = tickets;
        this.registry = registry;
        this.apps = apps;
        this.db = db;
        this.events = events;
        this.graph = graph;
        this.tools = tools;
        this.identities = identities;
    }

    @Transactional
    public Registry.Item<Plan> publish(Actor a, String key, Change change) {
        a.manage();
        identities.fresh(a);
        Plan plan;
        if (!change.enabled()) {
            if (change.expectedRevision() == 0) throw Fault.invalid("尚未发布");
            plan =
                    registry.resolve(
                            a,
                            Registry.Kind.WORKFLOW,
                            key + "@" + change.expectedRevision(),
                            Plan.class);
        } else {
            var def = change.config();
            def.check();
            for (var n : def.nodes()) {
                var e = n.effect();
                if (e != null && e.kind() == FlowDefinition.Operation.DISPATCH_TICKET)
                    tickets.endpoint(a.project());
                if (e != null
                        && e.kind() == FlowDefinition.Operation.PAUSE_SCHEDULE
                        && !Boolean.TRUE.equals(
                                graph.scheduled(a.project(), e.target(), e.version()))) throw Fault.conflict("请绑定正在启用的调度和当前版本");
            }
            var pins = new LinkedHashMap<String, UUID>();
            var fields = new TreeMap<String, List<String>>();
            for (var node : def.nodes())
                for (var job : node.jobs()) {
                    if (pins.containsKey(job.agent())) continue;
                    var app = apps.version(a, job.agent(), null);
                    pins.put(job.agent(), app.id());
                    fields.put(job.agent(), app.spec().inputNames());
                }
            if (fields.values().stream().flatMap(List::stream).distinct().count() > 32)
                throw Fault.invalid("流程业务参数不能超过 32 项");
            graph.validate(def);
            plan = new Plan(def, pins, fields);
        }
        var saved = registry.save(
                a,
                Registry.Kind.WORKFLOW,
                key,
                new Registry.Change<>(change.expectedRevision(), change.enabled(), plan),
                Plan.class);
        events.publishEvent(new io.cloudweave.projection.Visibility.Flow(
                a.project(), key, change.enabled(), saved.revision()));
        return saved;
    }

    static void authorize(Actor actor, String key, FlowDefinition.Effect e) {
        if (e.kind() == FlowDefinition.Operation.DISPATCH_TICKET) {
            if (!actor.canCall("dispatch_ticket", e.target())) throw Fault.forbidden();
        } else if (e.kind() == FlowDefinition.Operation.PAUSE_SCHEDULE) actor.manage();
        else if (!actor.canCall("export_report", key)) throw Fault.forbidden();
    }

    public Plan resolve(Actor a, String ref) {
        if (a.channel() == MemberProfile.Channel.DELEGATED) throw Fault.forbidden();
        identities.fresh(a);
        var plan = registry.resolve(a, Registry.Kind.WORKFLOW, ref, Plan.class);
        for (var n : plan.graph().nodes())
            if (n.effect() != null) authorize(a, ref.split("@")[0], n.effect());
        for (var pin : plan.releases().entrySet()) apps.version(a, pin.getKey(), pin.getValue());
        return plan;
    }

    // Review can expose optional tool output too. Recheck the actual object's ACL before
    // returning any material or accepting a decision, including direct requests by ID.
    public void checkReviewObjects(
            Actor reviewer, Plan plan, Map<String, String> input, List<String> visited) {
        if (reviewer.role() == MemberProfile.Role.OWNER) return;
        if (input == null) input = Map.of();
        var nodes = plan.graph().index();
        var fields = tools.parameters(reviewer);
        Set<String> checked = new HashSet<>();
        for (var point : visited) {
            for (var job : nodes.get(point).jobs()) {
                if (!checked.add(job.agent())) continue;
                var spec =
                        apps.version(reviewer, job.agent(), plan.releases().get(job.agent()))
                                .spec();
                for (var name : spec.tools()) {
                    if ("current_date".equals(name)) continue;
                    if (io.cloudweave.production.GuardPolicy.BOX_NAMES.contains(name)) {
                        if (!reviewer.canCall(name, job.agent())) throw Fault.forbidden();
                        continue;
                    }
                    var field = fields.get(name);
                    if (field == null) throw Fault.forbidden();
                    var value = input.get(field);
                    if (value != null && !reviewer.canCall(name, value)) throw Fault.forbidden();
                }
            }
        }
    }

    public List<Entry> visible(Actor a) {
        if (a.channel() == MemberProfile.Channel.DELEGATED) return List.of();
        var heads =
                db.query(
                        "select resource_key,revision from cw_resource where project=? and"
                                + " kind='WORKFLOW' and enabled order by resource_key",
                        (r, i) -> Map.entry(r.getString(1), r.getLong(2)),
                        a.project());
        var entries = new ArrayList<Entry>();
        for (var h : heads) {
            try {
                var plan = resolve(a, h.getKey() + "@" + h.getValue());
                var fields = new TreeSet<String>();
                plan.fields().values().forEach(fields::addAll);
                entries.add(new Entry(h.getKey(), h.getValue(), plan.graph().name(), fields));
            } catch (Fault e) {
                if (e.status != 403 && e.status != 404 && e.status != 409) throw e;
            }
        }
        return entries;
    }

    public List<Registry.Item<Plan>> history(Actor a) {
        return registry.list(a, Registry.Kind.WORKFLOW, Plan.class);
    }
}
