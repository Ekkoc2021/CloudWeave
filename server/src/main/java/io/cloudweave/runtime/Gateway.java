package io.cloudweave.runtime;

import io.cloudweave.governance.ProjectRules;
import io.cloudweave.identity.Actor;
import io.cloudweave.production.LaunchRules;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Resolve a route once, then reuse ordinary admission, input comparison, ACL and quota checks. */
@Service
public class Gateway {
    private final ProjectRules locks;
    private final LaunchRules rules;
    private final JdbcTemplate db;
    private final RunStore runs;

    Gateway(ProjectRules locks, LaunchRules rules, JdbcTemplate db, RunStore runs) {
        this.locks = locks;
        this.rules = rules;
        this.db = db;
        this.runs = runs;
    }

    @Transactional
    public Run create(Actor a, String idem, Run.Input input) {
        locks.lock(a.project());
        var previous =
                db.queryForList(
                        """
    select r.agent_key from cw_gateway_choice g join cw_run r on r.id=g.run_id
    where g.project=? and g.client=? and g.actor=? and g.idem_key=?
""",
                        String.class,
                        a.project(),
                        a.client(),
                        a.user(),
                        idem);
        if (!previous.isEmpty()) return runs.create(a, previous.getFirst(), idem, input);
        var key = rules.current(a.project()).config().destination(a);
        var run = runs.create(a, key, idem, input);
        db.update(
                "insert into cw_gateway_choice(project,client,actor,idem_key,run_id)"
                    + " values(?,?,?,?,?)",
                a.project(),
                a.client(),
                a.user(),
                idem,
                run.runId());
        return run;
    }
}
