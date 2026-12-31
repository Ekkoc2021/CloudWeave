package io.cloudweave.catalog;

import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

@Service
public class Catalog {
    private final JdbcTemplate db;
    private final Json json;
    private final PublishedSpecs publishedSpecs;
    private final io.cloudweave.cluster.ClusterRedis redis;
    private final Audit audit;
    private final List<ReleaseCheck> checks;
    private final ToolInputContract toolInputs;
    private final io.cloudweave.knowledge.RetrievalPlans retrieval;
    private final io.cloudweave.context.MemoryPlans memory;

    private final DeploymentGuard deployments;
    private final ReleasePolicy releasePolicy;

    public record Draft(
            long revision,
            AgentSpec spec,
            UUID activeId,
            long deploymentVersion,
            boolean requiresEvaluation,
            boolean requiresCanary,
            ReleasePolicy.CanaryLimits canaryLimits) {}

    public record Release(UUID id, long revision, Instant createdAt, boolean rollbackAllowed) {}

    public record Entry(
            String agentKey,
            String name,
            String description,
            AgentSpec.Mode mode,
            List<String> inputNames,
            List<String> requiredInputs,
            int requiredToolCount) {}

    public record Summary(String agentKey, String name, long revision) {}

    public List<Summary> drafts(Actor actor) {
        actor.manage();
        return db.query(
                "select agent_key,draft->>'name',revision from cw_agent where project=? order by"
                        + " agent_key",
                (r, n) -> new Summary(r.getString(1), r.getString(2), r.getLong(3)),
                actor.project());
    }

    public record Published(UUID id, AgentSpec spec) {}

    public Catalog(
            JdbcTemplate db,
            Json json,
            Audit audit,
            List<ReleaseCheck> checks,
            ToolInputContract toolInputs,
            io.cloudweave.knowledge.RetrievalPlans retrieval,
            io.cloudweave.context.MemoryPlans memory,
            DeploymentGuard deployments,
            ReleasePolicy releasePolicy,
            io.cloudweave.cluster.ClusterRedis redis) {
        this.redis = redis;
        this.deployments = deployments;
        this.releasePolicy = releasePolicy;
        this.memory = memory;
        this.retrieval = retrieval;
        this.toolInputs = toolInputs;
        this.db = db;
        this.json = json;
        this.publishedSpecs = new PublishedSpecs(json);
        this.audit = audit;
        this.checks = checks;
    }

    void preflight(Actor a, String key, AgentSpec spec, io.cloudweave.runtime.Run.Input input) {
        Json.key(key);
        a.edit(key);
        spec.check();
        if (input.inputs() != null && !spec.inputNames().containsAll(input.inputs().keySet()))
            throw Fault.invalid("包含未声明参数");
        if (spec.studio() != null) spec.studio().validate(input.message(), input.inputs());
        // Developers can validate their own draft and sample without probing admin resources.
        if (!a.admin()) return;
        validateDelegate(a, key, spec);
        toolInputs.verify(a, key, spec);
        toolInputs.validateInputs(a, spec, input.inputs());
        if (spec.delegate() != null) {
            var d = spec.delegate();
            var child = version(a, d.agent(), d.release()).spec();
            var fields = d.project(input.inputs());
            if (child.studio() != null) child.studio().validate(input.message(), fields);
            toolInputs.validateInputs(a, child, fields);
        }
        checks.forEach(check -> check.validate(a, spec));
    }

    @Transactional
    public Draft save(Actor actor, String key, long expected, AgentSpec spec) {
        actor.edit(key);
        Json.key(key);
        spec.check();
        if (!actor.admin()) {
            var previous =
                    expected == 0 ? ApiOutput.DEFAULT : draft(actor, key).spec().outputPolicy();
            if (!previous.equals(spec.outputPolicy())) throw Fault.forbidden();
        }
        int changed =
                expected == 0
                        ? db.update(
                                "insert into cw_agent(project,agent_key,revision,draft)"
                                        + " values(?,?,1,?::jsonb) on conflict do nothing",
                                actor.project(),
                                key,
                                json.write(spec))
                        : db.update(
                                "update cw_agent set draft=?::jsonb,revision=revision+1 where"
                                        + " project=? and agent_key=? and revision=?",
                                json.write(spec),
                                actor.project(),
                                key,
                                expected);
        if (changed != 1) throw Fault.conflict("草稿已变化，请重新加载");
        audit.record(actor, "draft.saved", key);
        return draft(actor, key);
    }

    public Draft draft(Actor actor, String key) {
        actor.edit(key);
        return db
                .query(
                        "select * from cw_agent where project=? and agent_key=?",
                        (r, n) ->
                                new Draft(
                                        r.getLong("revision"),
                                        json.read(r.getString("draft"), AgentSpec.class),
                                        r.getObject("active_id", UUID.class),
                                        r.getLong("deployment_version"),
                                        releasePolicy.shadow(actor, key) != null,
                                        releasePolicy.requiresCanary(actor, key),
                                        releasePolicy.canaryLimits(actor, key)),
                        actor.project(),
                        key)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    @Transactional
    public Release publish(Actor actor, String key, long expected) {
        return publish(actor, key, expected, null, null);
    }

    @Transactional
    public Release publish(
            Actor actor,
            String key,
            long expected,
            Long deploymentVersion,
            ReleasePolicy.Evidence evidence) {
        var state = deployments.lock(actor, key, deploymentVersion);
        var chosen = stage(actor, key, expected);
        deployments.publish(actor, key, state, chosen.id(), evidence);
        return chosen;
    }

    @Transactional
    public Release stage(Actor actor, String key, long expected) {
        actor.manage();
        lock(actor, key);
        var draft = draft(actor, key);
        if (draft.revision() != expected) throw Fault.conflict("请重新加载草稿");
        validateDelegate(actor, key, draft.spec());
        toolInputs.verify(actor, key, draft.spec());
        checks.forEach(c -> c.validate(actor, draft.spec()));
        db.update(
                """
                insert into cw_release(id,project,agent_key,revision,spec,created_by)
                values(?,?,?,?,?::jsonb,?) on conflict(project,agent_key,revision) do nothing
                """,
                UUID.randomUUID(),
                actor.project(),
                key,
                expected,
                json.write(draft.spec()),
                actor.user());
        var chosen =
                db.queryForObject(
                        "select id,revision,created_at from cw_release where project=? and"
                                + " agent_key=? and revision=?",
                        (r, n) ->
                                new Release(
                                        r.getObject(1, UUID.class),
                                        r.getLong(2),
                                        r.getTimestamp(3).toInstant(),
                                        false),
                        actor.project(),
                        key,
                        expected);
        audit.record(actor, "agent.staged", key + "/" + chosen.id());
        return chosen;
    }

    private void lock(Actor actor, String key) {
        if (db.queryForList(
                        "select revision from cw_agent where project=? and agent_key=? for update",
                        Long.class,
                        actor.project(),
                        key)
                .isEmpty()) throw Fault.missing();
    }

    public List<Release> history(Actor actor, String key) {
        return history(actor, key, Long.MAX_VALUE, Integer.MAX_VALUE);
    }

    public List<Release> history(Actor actor, String key, long before, int limit) {
        actor.manage();
        return db.query(
                """
                select r.id,r.revision,r.created_at,
                    live.revision is not null and r.revision < live.revision and exists(
                        select from cw_deployment d where d.release_id=r.id
                            and (not ? or d.evidence is not null))
                from cw_release r join cw_agent a using(project,agent_key)
                left join cw_release live on live.id=a.active_id
                where r.project=? and r.agent_key=? and r.revision < ?
                order by r.revision desc limit ?
                """,
                (r, n) ->
                        new Release(
                                r.getObject(1, UUID.class),
                                r.getLong(2),
                                r.getTimestamp(3).toInstant(),
                                r.getBoolean(4)),
                releasePolicy.shadow(actor, key) != null,
                actor.project(),
                key,
                before,
                limit);
    }

    @Transactional
    public void rollback(Actor actor, String key, UUID id) {
        rollback(actor, key, id, null);
    }

    @Transactional
    public Draft rollback(Actor actor, String key, UUID id, Long deploymentVersion) {
        var state = deployments.lock(actor, key, deploymentVersion);
        revalidate(actor, key, id);
        deployments.rollback(actor, key, state, id);
        return draft(actor, key);
    }

    @Transactional
    public void promote(
            Actor actor,
            String key,
            UUID id,
            DeploymentGuard.State state,
            ReleasePolicy.Evidence evidence) {
        actor.manage();
        revalidate(actor, key, id);
        deployments.promote(actor, key, state, id, evidence);
    }

    private void revalidate(Actor actor, String key, UUID id) {
        var spec = version(actor, key, id).spec();
        validateDelegate(actor, key, spec);
        checks.forEach(c -> c.validate(actor, spec));
    }

    // Public discovery and new runs share a single snapshot of the route switches.
    // Historical reads must remain available even after a model is retired.
    private static final String ROUTE_ENABLED =
            """
not exists (
    select 1 from cw_resource blocked
     where blocked.project=a.project and not blocked.enabled
       and ((blocked.kind='MODEL' and blocked.resource_key=split_part(r.spec->>'modelRef','@',1))
         or (blocked.kind='POLICY' and blocked.resource_key=split_part(r.spec->>'policyRef','@',1)))
)
""";

    public Published availableVersion(Actor actor, String key, UUID id) {
        return version(actor, key, id, true);
    }

    public Published version(Actor actor, String key, UUID id) {
        return version(actor, key, id, false);
    }

    private Published version(Actor actor, String key, UUID id, boolean admission) {
        if (!actor.canUse(key)) throw Fault.missing();
        // No public lookup passes a caller-supplied version. The first release may be read
        // by its evaluation worker before activation, never via the active-version route.
        boolean pinned = id != null && actor.admin();
        String visible = pinned
                ? """
(a.active_id is not null or exists (
    select from cw_eval_job e where e.project=a.project and e.agent_key=a.agent_key
        and e.release_id=r.id and e.mode='LIVE' and e.client=? and e.actor=?
))
"""
                : "a.active_id is not null";
        String sql =
                """
select r.id, encode(sha256(convert_to(r.spec::text, 'UTF8')), 'hex'), %s, c.epoch
from cw_agent a join cw_release r using(project,agent_key)
left join cw_cache_revision c using(project)
where project=? and agent_key=? and r.id=coalesce(?,a.active_id) and %s
"""
                        .formatted(admission ? ROUTE_ENABLED : "true", visible);
        Object[] arguments = pinned
                ? new Object[] {actor.project(), key, id, actor.client(), actor.user()}
                : new Object[] {actor.project(), key, id};
        var result =
                db
                        .query(
                                sql,
                                (r, n) -> {
                                    if (!r.getBoolean(3))
                                        throw new Fault(
                                                409, "RESOURCE_DISABLED", "应用依赖的模型或容错策略已停用");
                                    return new PublishedSpecs.Stamp(actor.project(), r.getObject(1, UUID.class),
                                            r.getObject(4, UUID.class), r.getString(2));
                                },
                                arguments)
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        var spec = publishedSpecs.resolve(result, redis, () -> db.query(
                "select spec::text from cw_release where project=? and agent_key=? and id=?",
                (rs, n) -> rs.getString(1), actor.project(), key, result.release())
                .stream().findFirst().orElseThrow(Fault::missing));
        return verify(actor, key, new Published(result.release(), spec));
    }

    /** Only use with a database row joined to the active agent and the run's pinned release. */
    public void checkSnapshot(Actor actor, String key, UUID release, String body) {
        if (!actor.canUse(key)) throw Fault.missing();
        verify(actor, key, new Published(release, publishedSpecs.decode(release, body)));
    }

    // A binding must refer to an actual current release. Inspect its shape before resolving
    // it, so a corrupt cycle cannot recurse through Catalog.version.
    public void validateDelegate(Actor actor, String parent, AgentSpec spec) {
        var binding = spec.delegate();
        if (binding == null) return;
        if (parent.equals(binding.agent()) || !actor.canUse(binding.agent()))
            throw Fault.forbidden();
        var leaf =
                db.query(
                        """
                        select r.spec from cw_agent a join cw_release r on r.id=a.active_id
                        where a.project=? and a.agent_key=? and r.id=?
                        """,
                        (rs, n) -> json.read(rs.getString(1), AgentSpec.class),
                        actor.project(),
                        binding.agent(),
                        binding.release());
        if (leaf.isEmpty()) throw Fault.conflict("子应用版本已变更，请重新审核绑定");
        var child = leaf.getFirst();
        if (child.delegate() != null || !child.inputNames().containsAll(binding.fields()))
            throw Fault.invalid("不允许嵌套派发或传递子应用未声明字段");
        if (child.studio() != null && child.studio().input() != null)
            for (var name : child.studio().input().path("required"))
                if (!binding.fields().contains(name.asText())) throw Fault.invalid("子任务缺少必传字段");
        verify(actor, binding.agent(), new Published(binding.release(), child));
    }

    private Published verify(Actor actor, String key, Published result) {
        if (result.spec().knowledgeBase() != null && !actor.canRead(result.spec().knowledgeBase()))
            throw Fault.missing();
        retrieval.verify(actor, result.spec());
        memory.resolve(actor, result.spec());
        toolInputs.verify(actor, key, result.spec());
        return result;
    }

    // Filter before applying the page size. Use the same deterministic order for cursors and rows.
    public List<Entry> visible(Actor actor, String cursor, int limit) {
        // Take one parameter snapshot per page, never query registration rows inside the result
        // mapper.
        var fields = toolInputs.parameters(actor);
        var enabled = new HashSet<>(fields.keySet());
        enabled.add("current_date");
        enabled.add(Delegate.TOOL);
        enabled.addAll(io.cloudweave.production.BoxGateway.NAMES);
        return db.query(
                """
select a.agent_key, r.spec->>'name', r.spec->>'description', r.spec->>'mode',
       coalesce(r.spec->'inputNames','[]'::jsonb),coalesce(r.spec->'requiredTools','[]'::jsonb)
  from cw_agent a join cw_release r on a.active_id=r.id
 where a.project=? and a.agent_key collate "C" > ?
   and (? or (jsonb_exists(?::jsonb,a.agent_key)
        and (r.spec->>'knowledgeBase' is null
             or jsonb_exists(?::jsonb,r.spec->>'knowledgeBase'))))
 and not exists (select 1 from cw_resource s where s.project=a.project and s.kind='SKILL'
 and not s.enabled and (s.resource_key=split_part(r.spec->>'skillRef','@',1)
or exists(select 1 from jsonb_array_elements(r.spec #> '{studio,skills}') route
where s.resource_key=split_part(route->>'ref','@',1))))
and (r.spec->>'memoryRef' is null or exists(
 select 1 from cw_resource h join cw_resource_version v using(project,kind,resource_key)
 where h.project=a.project and h.kind='MEMORY' and h.enabled
 and v.resource_key||'@'||v.revision::text=r.spec->>'memoryRef'))
and (r.spec->>'retrievalRef' is null or exists(
 select 1 from cw_resource h join cw_resource_version v using(project,kind,resource_key)
 where h.project=a.project and h.kind='RETRIEVAL' and h.enabled
 and v.resource_key||'@'||v.revision::text=r.spec->>'retrievalRef'
 and (? or v.config->'additionalBases' <@ ?::jsonb)))
and coalesce(r.spec->'tools','[]'::jsonb) <@ ?::jsonb
and %s
order by a.agent_key collate "C" limit ?
"""
                        .formatted(ROUTE_ENABLED),
                (r, n) -> {
                    var required = json.read(r.getString(6), String[].class);
                    return new Entry(
                                r.getString(1),
                                r.getString(2),
                                r.getString(3),
                                AgentSpec.Mode.valueOf(r.getString(4)),
                                List.of(json.read(r.getString(5), String[].class)),
                                Arrays.stream(required)
                                        .map(fields::get)
                                        .filter(Objects::nonNull)
                                        .distinct()
                                        .sorted()
                                        .toList(),
                                required.length);
                },
                actor.project(),
                cursor,
                actor.admin(),
                json.write(actor.agents()),
                json.write(actor.knowledge()),
                actor.admin(),
                json.write(actor.knowledge()),
                json.write(enabled),
                limit);
    }
}
