package io.cloudweave.governance;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProjectRules {
    public record Version(long revision, Quota config) {}

    private final JdbcTemplate db;
    private final Registry registry;
    private final Json json;
    private final QuotaWindows windows;
    private final WindowAudit audit;
    private final Identities identities;

    public ProjectRules(
            JdbcTemplate db,
            Registry registry,
            Json json,
            Identities identities,
            QuotaWindows windows,
            WindowAudit audit) {
        this.db = db;
        this.registry = registry;
        this.windows = windows;
        this.audit = audit;
        this.json = json;
        this.identities = identities;
    }

    public Version current(String project) {
        return db
                .query(
                        """
select revision,v.config from cw_resource r join cw_resource_version v using(project,kind,resource_key,revision)
where project=? and kind='QUOTA' and resource_key='project'
""",
                        (r, i) -> new Version(r.getLong(1), json.read(r.getString(2), Quota.class)),
                        project)
                .stream()
                .findFirst()
                .orElseGet(() -> new Version(0, Quota.defaults()));
    }

    // Rules are live, shared by every app revision. Reuse the admission lock on changes.
    public long lock(String project) {
        long start = System.nanoTime();
        db.query(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                rs -> {},
                "cw.project." + project);
        return (System.nanoTime() - start) / 1000;
    }

    // Billing never waits for a worker or the admission lock. A rule update takes both in this
    // order.
    long billingLock(String project) {
        long start = System.nanoTime();
        db.query(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                rs -> {},
                "cw.billing." + project);
        return (System.nanoTime() - start) / 1000;
    }

    @Transactional
    public Version update(Actor a, Registry.Change<Quota> change) {
        a.own();
        change.config().check();
        if (!change.enabled()) throw Fault.invalid("项目规则必须生效，可发布新版本恢复默认值");
        lock(a.project());
        billingLock(a.project());
        identities.fresh(a);
        if (windows.effective(change.config()) == QuotaWindows.Mode.SECOND)
            audit.requireConsistent(a.project());
        var saved = registry.save(a, Registry.Kind.QUOTA, "project", change, Quota.class);
        return new Version(saved.revision(), saved.config());
    }
}
