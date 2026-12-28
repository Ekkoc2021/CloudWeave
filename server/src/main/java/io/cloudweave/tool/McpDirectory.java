package io.cloudweave.tool;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.tool.McpContracts.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

/**
 * Configuration is immutable even after retirement. Audit and each state transition commit
 * together.
 */
@Service
class McpDirectory {
    record Registration(
            String alias,
            Status status,
            Proposal config,
            String parameter,
            String submittedBy,
            Instant createdAt,
            com.fasterxml.jackson.databind.JsonNode contract) {}

    record Review(
            String alias, Status status, String decidedBy, String reason, Instant decidedAt) {}

    record Page(List<Preview> items, int total) {}

    private record Stored(Registration row, String endpoint) {
        com.fasterxml.jackson.databind.JsonNode contract() {
            return row.contract();
        }
    }

    private final JdbcTemplate db;
    private final Json json;
    private final TransactionTemplate tx;
    private final McpSettings settings;
    private final EnterpriseSettings enterprise;
    private final HttpTools http;
    private final ReadOnlyMcp remote;
    private final Audit audit;
    private final Identities identities;

    McpDirectory(
            JdbcTemplate db,
            Json json,
            TransactionTemplate tx,
            McpSettings settings,
            EnterpriseSettings enterprise,
            HttpTools http,
            ReadOnlyMcp remote,
            Audit audit,
            Identities identities) {
        this.db = db;
        this.json = json;
        this.tx = tx;
        this.settings = settings;
        this.enterprise = enterprise;
        this.http = http;
        for (var op : enterprise.http()) {
            if (settings.servers().stream()
                            .anyMatch(
                                    m ->
                                            m.project().equals(op.project())
                                                    && m.alias().equals(op.server()))
                    || settings.tools().stream()
                            .anyMatch(
                                    b ->
                                            b.project().equals(op.project())
                                                    && b.name().equals(op.alias())))
                throw Fault.invalid("HTTP 与 MCP 连接重名");
        }
        this.remote = remote;
        this.audit = audit;
        this.identities = identities;
        var keys = new HashSet<String>();
        for (var s : settings.servers()) {
            if (!Json.key(s.alias()).matches("[a-z][a-z0-9]{0,19}")
                    || !keys.add(Json.key(s.project()) + "/" + s.alias())
                    || s.allowedTools().isEmpty()) throw Fault.invalid("MCP 连接别名重复、格式错误或未声明允许的工具");
            ReadOnlyMcp.endpoint(s.endpoint());
            for (String tool : s.allowedTools()) {
                var alias = s.alias() + "_" + tool;
                if (!tool.matches("[a-z][a-z0-9_-]{0,42}")
                        || reserved(alias)
                        || settings.tools().stream()
                                .anyMatch(
                                        b ->
                                                b.project().equals(s.project())
                                                        && b.name().equals(alias)))
                    throw Fault.invalid("动态 MCP 名称无效或与已登记工具冲突");
            }
        }
        // A later deployment cannot turn a retired dynamic alias into a static grant.
        for (var b : settings.tools()) {
            if (Boolean.TRUE.equals(
                    db.queryForObject(
                            "select exists(select 1 from cw_mcp_registration where project=? and"
                                    + " alias=?)",
                            Boolean.class,
                            b.project(),
                            b.name()))) throw Fault.invalid("静态工具占用了已登记的动态别名");
        }
    }

    static boolean reserved(String name) {
        return io.cloudweave.production.BoxGateway.NAMES.contains(name)
                || Set.of(
                                "load_skill",
                                "search_tools",
                                "current_date",
                                "export_report",
                                "dispatch_ticket",
                                "pause_schedule",
                                io.cloudweave.catalog.Delegate.TOOL)
                        .contains(name);
    }

    List<String> servers(Actor actor) {
        actor.manage();
        return settings.servers().stream()
                .filter(s -> s.project().equals(actor.project()))
                .map(McpSettings.Server::alias)
                .toList();
    }

    private McpSettings.Server server(Actor actor, String alias) {
        return settings.servers().stream()
                .filter(s -> s.project().equals(actor.project()) && s.alias().equals(alias))
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    Page discover(Actor actor, String alias, String q, int offset, int limit) {
        actor.manage();
        if (offset < 0 || limit < 1 || limit > 50 || q.length() > 120)
            throw Fault.invalid("分页或搜索条件超限");
        var result =
                discoverable(server(actor, alias)).stream()
                        .map(Verified::preview)
                        .filter(
                                t ->
                                        (t.remote() + " " + t.description())
                                                .toLowerCase(Locale.ROOT)
                                                .contains(q.strip().toLowerCase(Locale.ROOT)))
                        .sorted(Comparator.comparing(Preview::remote))
                        .toList();
        identities.fresh(actor);
        return new Page(result.stream().skip(offset).limit(limit).toList(), result.size());
    }

    private List<Verified> discoverable(McpSettings.Server server) {
        var list = new ArrayList<Verified>();
        for (var tool : remote.discover(server)) {
            var v = tool.preview();
            var field = v.parameter();
            if (v.schema().path("properties").size() > 1) {
                field =
                        enterprise
                                .objectField(server.project(), server.alias(), v.remote())
                                .orElse(null);
                if (field == null || !McpContracts.objectKey(v.schema(), field)) continue;
            }
            list.add(
                    new Verified(
                            new Preview(v.remote(), field, v.description(), v.schema()),
                            JointAccess.pin(
                                    tool.contract(),
                                    enterprise.joint(
                                            server.project(), server.alias() + "_" + v.remote()),
                                    json)));
        }
        return list;
    }

    private Verified inspect(McpSettings.Server server, String name) {
        return discoverable(server).stream()
                .filter(t -> t.preview().remote().equals(name))
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    Registration submit(Actor a, Proposal p) {
        a.manage();
        var s = server(a, p.server());
        var verified = inspect(s, p.remote());
        return register(a, p, verified, s.endpoint());
    }

    Registration submitHttp(
            Actor a, Proposal p, com.fasterxml.jackson.databind.JsonNode input, String pointer) {
        a.manage();
        var op = enterprise.find(a.project(), p.server(), p.remote()).orElseThrow(Fault::forbidden);
        if (p.reconnect()) throw Fault.invalid("HTTP 操作不支持自动重放");
        return register(a, p, http.verify(op, input, pointer), op.address());
    }

    private Registration register(Actor a, Proposal p, Verified verified, String endpoint) {
        return tx.execute(
                status -> {
                    identities.fresh(a);
                    if (db.update(
                                    """
insert into cw_mcp_registration(project,alias,status,config,contract,endpoint,submitted_by,parameter)
values(?,?,'PENDING',?::jsonb,?::jsonb,?,?,?) on conflict do nothing
""",
                                    a.project(),
                                    p.alias(),
                                    json.write(p),
                                    json.write(verified.contract()),
                                    endpoint,
                                    a.user(),
                                    verified.preview().parameter())
                            != 1) throw Fault.conflict("该工具标识已登记或已封存");
                    audit.record(a, "mcp.submitted", p.alias());
                    return get(a, p.alias()).row();
                });
    }

    Registration decide(Actor a, String alias, Decision decision) {
        a.own();
        var current = get(a, alias);
        var next = decision.status();
        if (next == Status.PENDING) throw Fault.invalid("不支持回退审批状态");
        var expected = next == Status.REVOKED ? Status.APPROVED : Status.PENDING;
        if (current.row().status() != expected) throw Fault.conflict("登记状态已变更");
        if (next == Status.APPROVED) {
            if (current.row().submittedBy().equals(a.user())) throw Fault.forbidden();
            var p = current.row().config();
            boolean changed;
            if (current.contract().has("http")) {
                var op =
                        enterprise
                                .find(a.project(), p.server(), p.remote())
                                .orElseThrow(Fault::forbidden);
                changed =
                        !op.address().equals(current.endpoint())
                                || !http.current(op, current.contract());
            } else {
                var s = server(a, p.server());
                var live = inspect(s, p.remote());
                changed =
                        !s.endpoint().equals(current.endpoint())
                                || !live.contract().equals(current.contract())
                                || !live.preview().parameter().equals(current.row().parameter());
            }
            if (changed) throw Fault.conflict("连接或工具定义已改变，请重新审核");
        }
        return tx.execute(
                status -> {
                    identities.fresh(a);
                    if (db.update(
                                    "update cw_mcp_registration set status=? where project=? and"
                                            + " alias=? and status=?",
                                    next.name(),
                                    a.project(),
                                    alias,
                                    expected.name())
                            != 1) throw Fault.conflict("登记状态已变更");
                    db.update(
                            "insert into cw_mcp_decision(project,alias,status,decided_by,reason)"
                                    + " values(?,?,?,?,?)",
                            a.project(),
                            alias,
                            next.name(),
                            a.user(),
                            decision.reason());
                    audit.record(a, "mcp." + next.name().toLowerCase(Locale.ROOT), alias);
                    return get(a, alias).row();
                });
    }

    List<Review> reviews(Actor actor) {
        actor.manage();
        return db.query(
                "select * from cw_mcp_decision where project=? order by decided_at desc limit 100",
                (r, i) ->
                        new Review(
                                r.getString("alias"),
                                Status.valueOf(r.getString("status")),
                                r.getString("decided_by"),
                                r.getString("reason"),
                                r.getTimestamp("decided_at").toInstant()),
                actor.project());
    }

    List<Registration> registrations(Actor actor) {
        actor.manage();
        return rows(actor, "").stream().map(Stored::row).toList();
    }

    private Stored get(Actor a, String alias) {
        return rows(a, " and alias=?", alias).stream().findFirst().orElseThrow(Fault::missing);
    }

    private List<Stored> rows(Actor actor, String condition, Object... args) {
        var params = new ArrayList<Object>();
        params.add(actor.project());
        params.addAll(Arrays.asList(args));
        return db.query(
                "select * from cw_mcp_registration where project=?"
                        + condition
                        + " order by created_at desc",
                (r, i) ->
                        new Stored(
                                new Registration(
                                        r.getString("alias"),
                                        Status.valueOf(r.getString("status")),
                                        json.read(r.getString("config"), Proposal.class),
                                        r.getString("parameter"),
                                        r.getString("submitted_by"),
                                        r.getTimestamp("created_at").toInstant(),
                                        json.read(
                                                r.getString("contract"),
                                                com.fasterxml.jackson.databind.JsonNode.class)),
                                r.getString("endpoint")),
                params.toArray());
    }

    Map<String, String> parameters(Actor a) {
        var permitted = new HashMap<String, String>();
        for (var s : settings.servers())
            if (s.project().equals(a.project()))
                for (String t : s.allowedTools()) permitted.put(s.alias() + "_" + t, s.endpoint());
        for (var op : enterprise.http())
            if (op.project().equals(a.project())) permitted.put(op.alias(), op.address());
        if (permitted.isEmpty()) return Map.of();
        return db.query(
                "select alias,endpoint,parameter from cw_mcp_registration where project=? and"
                        + " status='APPROVED'",
                rs -> {
                    var fields = new HashMap<String, String>();
                    while (rs.next()) {
                        String name = rs.getString("alias");
                        if (rs.getString("endpoint").equals(permitted.get(name)))
                            fields.put(name, rs.getString("parameter"));
                    }
                    return fields;
                },
                a.project());
    }

    List<Target> active(Actor a, Collection<String> names) {
        if (names.isEmpty()) return List.of();
        var records =
                rows(
                        a,
                        " and status='APPROVED' and jsonb_exists(?::jsonb,alias)",
                        json.write(names));
        var targets = new ArrayList<Target>();
        for (var item : records) {
            var row = item.row();
            var p = row.config();
            if (item.contract().has("http")) {
                var op =
                        enterprise
                                .find(a.project(), p.server(), p.remote())
                                .orElseThrow(Fault::forbidden);
                if (!op.address().equals(item.endpoint()) || !http.current(op, item.contract()))
                    throw Fault.conflict("已批准的 HTTP 工具配置已变化");
                var b =
                        new McpSettings.Binding(
                                a.project(),
                                row.alias(),
                                p.description(row.parameter()),
                                item.endpoint(),
                                row.parameter(),
                                null);
                targets.add(
                        new Target(
                                b, p.remote(), p.maxChars(), false, item.contract(), op.server()));
                continue;
            }
            var expected =
                    JointAccess.pin(
                            JointAccess.remote(item.contract()),
                            enterprise.joint(a.project(), row.alias()),
                            json);
            if (!expected.equals(item.contract())) throw Fault.conflict("工具联合授权已变更，请重新登记");
            if (item.contract().path("inputSchema").path("properties").size() > 1
                    && !enterprise
                            .objectField(a.project(), p.server(), p.remote())
                            .filter(row.parameter()::equals)
                            .isPresent()) throw Fault.forbidden();
            for (var server : settings.servers()) {
                if (server.project().equals(a.project())
                        && server.alias().equals(p.server())
                        && server.endpoint().equals(item.endpoint())
                        && server.allowedTools().contains(p.remote())) {
                    var binding =
                            new McpSettings.Binding(
                                    a.project(),
                                    row.alias(),
                                    p.description(row.parameter()),
                                    server.endpoint(),
                                    row.parameter(),
                                    server.bearer());
                    targets.add(
                            new Target(
                                    binding,
                                    p.remote(),
                                    p.maxChars(),
                                    p.reconnect(),
                                    item.contract(),
                                    server.alias()));
                }
            }
        }
        return targets;
    }
}
