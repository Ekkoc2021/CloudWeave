package io.cloudweave.governance;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Idempotent under duplicate and out-of-order outbox delivery. Protects both fused and atomic SQL. */
@Service
public class RateProjection implements Ledger.PolicySync {
    private final JdbcTemplate db;
    private final Json json;
    private final ProjectRulesPort rules;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public RateProjection(JdbcTemplate db, Json json, ProjectRulesPort rules,
                          org.springframework.transaction.PlatformTransactionManager manager) {
        this.db = db;
        this.json = json;
        this.rules = rules;
        this.tx = new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    @Override
    public void verify(String project) {
        // Never silently treat a pending or a failed projection as a free/default tariff.
        var current = rules.current(project);
        var projection = local(project);
        if (projection.revision() < current.revision()) {
            var rate = new BillingPort.Rate(project, current.revision(), current.config());
            tx.executeWithoutResult(ignored -> apply(rate));
        } else if (!projection.equals(current)) {
            throw Fault.conflict("费率版本发生变化，请重试");
        }
    }

    @Override
    public ProjectRulesPort.Version local(String project) {
        return db.query("select revision,config from cw_project_rate where project=?",
                (row, n) -> new ProjectRulesPort.Version(row.getLong(1), json.read(row.getString(2), Quota.class)),
                project).stream().findFirst().orElseGet(() -> new ProjectRulesPort.Version(0, Quota.defaults()));
    }

    @Transactional
    public boolean apply(BillingPort.Rate rate) {
        if (rate.revision() < 1 || rate.project() == null || rate.quota() == null)
            throw Fault.invalid("无效的计费投影");
        rate.quota().check();
        rules.billingLock(rate.project());
        var config = json.write(rate.quota());
        int changed = db.update("""
                insert into cw_project_rate(project,revision,config) values(?,?,?::jsonb)
                on conflict(project) do update set revision=excluded.revision,config=excluded.config
                where cw_project_rate.revision < excluded.revision
                """,rate.project(),rate.revision(),config);
        if (changed == 0 && !Boolean.TRUE.equals(db.queryForObject("""
                select revision > ? or config=?::jsonb from cw_project_rate where project=?
                """, Boolean.class, rate.revision(), config, rate.project())))
            throw Fault.conflict("相同费率版本的配置不一致");
        return true;
    }
}
