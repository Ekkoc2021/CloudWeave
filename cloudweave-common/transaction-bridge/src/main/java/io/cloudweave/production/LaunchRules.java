package io.cloudweave.production;

import io.cloudweave.common.*;
import io.cloudweave.governance.ProjectRules;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LaunchRules {
    public record Version(long revision, LaunchPolicy config) {}

    private final JdbcTemplate db;
    private final Json json;
    private final Registry registry;
    private final ProjectRules locks;
    private final Identities identities;

    public LaunchRules(
            JdbcTemplate db,
            Json json,
            Registry registry,
            ProjectRules locks,
            Identities identities) {
        this.db = db;
        this.json = json;
        this.registry = registry;
        this.locks = locks;
        this.identities = identities;
    }

    public Version current(String project) {
        return db
                .query(
                        """
select revision,config from cw_resource join cw_resource_version using(project,kind,resource_key,revision)
where project=? and kind='LAUNCH' and resource_key='project'
""",
                        (r, n) ->
                                new Version(
                                        r.getLong(1),
                                        json.read(r.getString(2), LaunchPolicy.class)),
                        project)
                .stream()
                .findFirst()
                .orElseGet(() -> new Version(0, LaunchPolicy.defaults()));
    }

    @Transactional
    public Version save(Actor actor, Registry.Change<LaunchPolicy> change) {
        actor.own();
        if (!change.enabled()) throw Fault.invalid("准入策略必须生效");
        change.config().check();
        locks.lock(actor.project());
        identities.fresh(actor);
        for (var key :
                change.config().routes().stream()
                        .map(LaunchPolicy.Route::agent)
                        .distinct()
                        .toList()) {
            if (!Boolean.TRUE.equals(
                    db.queryForObject(
                            "select exists(select 1 from cw_agent where project=? and agent_key=?"
                                + " and active_id is not null)",
                            Boolean.class,
                            actor.project(),
                            key))) throw Fault.invalid("路由目标须为本项目已发布应用");
        }
        var saved =
                registry.save(actor, Registry.Kind.LAUNCH, "project", change, LaunchPolicy.class);
        return new Version(saved.revision(), saved.config());
    }
}
