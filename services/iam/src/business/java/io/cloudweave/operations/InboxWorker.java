package io.cloudweave.operations;

import io.cloudweave.production.Drain;

import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Lock the routing policy before its tasks. A tick only writes local notification records. */
@Component
@ConditionalOnProperty(name = "cw.worker-enabled", matchIfMissing = true)
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.OPERATIONS)
class InboxWorker {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DutyStore duty;
    private final DutyLifecycle lifecycle;
    private final InboxStore store;
    private final TaskNotices notices;
    private final InboxProjection projection;
    private final Drain drain;
    private String afterProject = "";

    InboxWorker(
            JdbcTemplate db,
            PlatformTransactionManager manager,
            DutyStore duty,
            DutyLifecycle lifecycle,
            InboxStore store,
            TaskNotices notices,
            InboxProjection projection,
            Drain drain) {
        this.projection = projection;
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        tx.setTimeout(12);
        this.duty = duty;
        this.lifecycle = lifecycle;
        this.store = store;
        this.notices = notices;
        this.drain = drain;
    }

    @Scheduled(fixedDelayString = "${cw.inbox.tick-ms:3000}")
    void tick() {
        if (!drain.acquire()) return;
        try {
            projection.refresh();
            var projects =
                    db.queryForList(
                            """
select d.project from cw_duty_policy d join cw_space_project p using(project)
join cw_space_tenant t using(tenant)
where p.enabled and t.enabled and d.enabled and
 (d.pending_until<=statement_timestamp() or exists
    (select from cw_inbox_task i where i.project=d.project and i.next_at<=statement_timestamp()))
order by (d.project>?) desc,d.project limit 32
""",
                            String.class,
                            afterProject);
            for (var project : projects) {
                if (!drain.accepting()) break;
                afterProject = project;
                try {
                    tx.executeWithoutResult(s -> process(project));
                } catch (RuntimeException e) {
                    LoggerFactory.getLogger(InboxWorker.class)
                            .warn(
                                    "Inbox tick rolled back project={} reason={}",
                                    project,
                                    e.getClass().getSimpleName());
                }
            }
        } finally {
            drain.release();
        }
    }

    private void process(String project) {
        if (db.queryForList(
                        "select project from cw_duty_policy where project=? and enabled for update"
                                + " skip locked",
                        String.class,
                        project)
                .isEmpty()) return;
        lifecycle.expire(project);
        var policy = duty.load(project, false).policy();
        var tasks = store.due(project, policy.mcpSlaMinutes());
        var now = duty.now();
        var recipients = notices.batch(project);
        for (var task : tasks) notices.advance(task, policy, now, recipients);
    }
}
