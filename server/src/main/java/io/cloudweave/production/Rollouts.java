package io.cloudweave.production;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.CRC32;

@Service
public class Rollouts {
    public enum Action {
        START,
        WEIGHT,
        STOP,
        PROMOTE
    }

    public record Change(
            @NotNull Action action,
            @PositiveOrZero long expectedVersion,
            @Positive long draftRevision,
            @Min(1) @Max(99) int percent,
            @Min(1) @Max(10000) int minimum,
            @Min(1) @Max(100) int maxError,
            @PositiveOrZero Long expectedDeploymentVersion,
            ReleasePolicy.Evidence evidence) {}

    public record Route(UUID trial, UUID release) {}

    public record Stats(long ok, long failed, long running) {
        long total() {
            return ok + failed;
        }

        boolean trips(int minimum, int threshold) {
            return total() >= minimum && 100 * failed >= threshold * total();
        }
    }

    public record Trial(
            String key,
            long version,
            UUID stable,
            UUID candidate,
            UUID trial,
            int percent,
            int minimum,
            int maxError,
            String status) {}

    public record View(Trial rollout, Stats stable, Stats candidate) {}

    private final JdbcTemplate db;
    private final Catalog apps;
    private final DeploymentGuard deployments;
    private final ReleasePolicy policy;
    private final Audit audit;
    private final Identities access;

    public Rollouts(
            JdbcTemplate db,
            Catalog apps,
            DeploymentGuard deployments,
            ReleasePolicy policy,
            Audit audit,
            Identities access) {
        this.db = db;
        this.apps = apps;
        this.deployments = deployments;
        this.policy = policy;
        this.audit = audit;
        this.access = access;
    }

    private Trial find(String project, String key) {
        return db
                .query(
                        "select * from cw_rollout where project=? and agent_key=?",
                        (r, n) ->
                                new Trial(
                                        key,
                                        r.getLong("version"),
                                        r.getObject("stable", UUID.class),
                                        r.getObject("candidate", UUID.class),
                                        r.getObject("trial", UUID.class),
                                        r.getInt("percent"),
                                        r.getInt("minimum"),
                                        r.getInt("max_error"),
                                        r.getString("status")),
                        project,
                        key)
                .stream()
                .findFirst()
                .orElse(null);
    }

    private Stats stats(UUID trial, UUID release) {
        return db.queryForObject(
                """
select count(*) filter(where status='completed'),count(*) filter(where status='failed'),
count(*) filter(where status in ('queued','running')) from cw_run where trial=? and release_id=?
""",
                (r, n) -> new Stats(r.getLong(1), r.getLong(2), r.getLong(3)),
                trial,
                release);
    }

    public View view(Actor a, String key) {
        a.manage();
        access.fresh(a);
        var t = find(a.project(), Json.key(key));
        return t == null
                ? new View(null, null, null)
                : new View(t, stats(t.trial, t.stable), stats(t.trial, t.candidate));
    }

    static int bucket(String project, String key, String user) {
        var crc = new CRC32();
        crc.update((project + "\n" + key + "\n" + user).getBytes(StandardCharsets.UTF_8));
        return (int) (crc.getValue() % 100);
    }

    static boolean compatible(AgentSpec a, AgentSpec b) {
        return a.mode() == b.mode()
                && Objects.equals(a.knowledgeBase(), b.knowledgeBase())
                && a.inputNames().equals(b.inputNames())
                && Objects.equals(a.studio(), b.studio())
                && a.tools().equals(b.tools())
                && a.requiredTools().equals(b.requiredTools())
                && Objects.equals(a.skillRef(), b.skillRef())
                && a.skill().equals(b.skill())
                && Objects.equals(a.retrievalRef(), b.retrievalRef())
                && Objects.equals(a.memoryRef(), b.memoryRef());
    }

    // Called inside the admission transaction. Never assign an in-flight workflow a new release.
    public Route choose(Actor a, String key, UUID active) {
        var t = find(a.project(), key);
        if (t == null || !t.status.equals("ACTIVE")) return null;
        if (!t.stable.equals(active)) throw Fault.conflict("应用版本变化，请重试");
        // A stricter deployment policy can also invalidate a trial started by an older replica.
        if (!policy.permitsCanary(a, key, t.minimum, t.maxError, t.percent)
                || stats(t.trial, t.candidate).trips(t.minimum, t.maxError)) {
            close(a, t, "TRIPPED");
            deployments.routeChanged(a, key, t.stable);
            return null;
        }
        return new Route(
                t.trial, bucket(a.project(), key, a.user()) < t.percent ? t.candidate : active);
    }

    @Transactional
    public View change(Actor a, String key, Change c) {
        var state = deployments.lock(a, key, c.expectedDeploymentVersion());
        var t = find(a.project(), key);
        if ((t == null ? 0 : t.version) != c.expectedVersion()) throw Fault.conflict("灰度版本已变更");
        boolean active = t != null && t.status.equals("ACTIVE");
        if (c.action == Action.START) {
            if (active) throw Fault.conflict("请先结束当前灰度");
            policy.checkCanary(a, key, c.minimum, c.maxError, c.percent);
            var stable = apps.version(a, key, null);
            var draft = apps.draft(a, key);
            if (!compatible(stable.spec(), draft.spec()))
                throw Fault.invalid("灰度需保持应用能力、输入、工具、知识、记忆与技能契约不变");
            var next = apps.stage(a, key, c.draftRevision);
            if (next.id().equals(stable.id())) throw Fault.invalid("请先保存新草稿");
            deployments.verifyEvidence(a, key, next.id(), c.evidence());
            db.update(
                    """
insert into cw_rollout(project,agent_key,version,stable,candidate,trial,percent,minimum,max_error,status)
values(?,?,?,?,?,?,?,?,?,'ACTIVE')
on conflict(project,agent_key) do update set version=excluded.version,stable=excluded.stable,
candidate=excluded.candidate,trial=excluded.trial,percent=excluded.percent,minimum=excluded.minimum,
max_error=excluded.max_error,status='ACTIVE',changed_at=clock_timestamp()
""",
                    a.project(),
                    key,
                    c.expectedVersion + 1,
                    stable.id(),
                    next.id(),
                    UUID.randomUUID(),
                    c.percent,
                    c.minimum,
                    c.maxError);
            audit.record(a, "rollout.started", key + "/" + next.id());
        } else {
            if (!active) throw Fault.conflict("没有运行中的灰度");
            switch (c.action) {
                case STOP -> close(a, t, "STOPPED");
                case WEIGHT -> {
                    policy.checkCanary(a, key, t.minimum, t.maxError, c.percent);
                    db.update(
                            "update cw_rollout set"
                                + " percent=?,version=version+1,changed_at=clock_timestamp() where"
                                + " project=? and agent_key=?",
                            c.percent,
                            a.project(),
                            key);
                    audit.record(a, "rollout.weight", key + "/" + c.percent);
                }
                case PROMOTE -> {
                    policy.checkCanary(a, key, t.minimum, t.maxError, t.percent);
                    var s = stats(t.trial, t.candidate);
                    if (s.total() < t.minimum || s.running > 0 || s.trips(t.minimum, t.maxError))
                        throw Fault.conflict("样本不足、有在途任务或错误率过高");
                    close(a, t, "PROMOTED");
                    apps.promote(a, key, t.candidate, state, c.evidence());
                }
                default -> throw Fault.invalid("不能执行该操作");
            }
        }
        if (c.action() != Action.PROMOTE) deployments.routeChanged(a, key, state.active());
        return view(a, key);
    }

    private void close(Actor a, Trial t, String state) {
        if (db.update(
                        "update cw_rollout set"
                                + " status=?,version=version+1,changed_at=clock_timestamp() where"
                                + " project=? and agent_key=? and version=? and status='ACTIVE'",
                        state,
                        a.project(),
                        t.key,
                        t.version)
                != 1) throw Fault.conflict("灰度状态已改变");
        audit.record(a, "rollout." + state.toLowerCase(Locale.ROOT), t.key + "/" + t.candidate);
    }
}

@RestController
@RequestMapping("/admin/rollouts/{key}")
record RolloutApi(Rollouts rollouts) {
    @GetMapping
    Rollouts.View read(@Caller Actor a, @PathVariable String key) {
        return rollouts.view(a, key);
    }

    @PutMapping
    Rollouts.View update(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Rollouts.Change c) {
        return rollouts.change(a, key, c);
    }
}
