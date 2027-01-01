package io.cloudweave.operations;

import io.cloudweave.operations.WorkFeed.Source;
import io.cloudweave.operations.WorkFeed.Update;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

/** Apply signed source snapshots in a local transaction. A lagging replica cannot resurrect a tombstone. */
@Component
final class InboxProjection {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Optional<WorkFeed> feed;

    InboxProjection(JdbcTemplate db, PlatformTransactionManager manager, Optional<WorkFeed> feed) {
        this.db = db;
        tx = new TransactionTemplate(manager);
        tx.setTimeout(10);
        this.feed = feed;
    }

    void refresh() {
        feed.ifPresent(queue -> {
            for (Source source : Source.values()) {
                try {
                    var updates = queue.pull(source, 150).entries();
                    if (updates.isEmpty()) continue;
                    tx.executeWithoutResult(status -> updates.forEach(event -> apply(source, event)));
                    queue.ack(source, updates.stream().map(Update::id).toList());
                } catch (RuntimeException failed) {
                    LoggerFactory.getLogger(InboxProjection.class).warn(
                            "Inbox projection delayed source={} reason={}", source, failed.getClass().getSimpleName());
                }
            }
        });
    }

    void apply(Source source, Update event) {
        boolean owned = switch (source) {
            case RUNTIME -> event.ref().startsWith("FLOW:");
            case TOOL -> event.ref().startsWith("TOOL:") || event.ref().startsWith("MCP:");
        };
        if (!owned || event.id() <= 0) throw new IllegalArgumentException("Invalid inbox source");
        int advanced = db.update("""
                insert into cw_work_cursor(origin,project,ref,last_seen) values(?,?,?,?)
                on conflict(origin,project,ref) do update set last_seen=excluded.last_seen
                where cw_work_cursor.last_seen<excluded.last_seen
                """, source.name(), event.project(), event.ref(), event.id());
        if (advanced == 0) return;
        if (event.item() == null) {
            db.update("delete from cw_inbox_task where project=? and ref=?", event.project(), event.ref());
            return;
        }
        // New cycle, new notification history. Never copy source-side reminder fields into IAM.
        db.update("delete from cw_inbox_task where project=? and ref=? and cycle<>(?::jsonb->>'cycle')::uuid",
                event.project(), event.ref(), event.item());
        int changed = db.update("""
                insert into cw_inbox_task(project,ref,cycle,requester,client,title,opened_at,due_at,state,deployment,next_at)
                select project,ref,cycle,requester,client,title,opened_at,due_at,state,deployment,next_at
                from jsonb_populate_record(null::cw_inbox_task,?::jsonb)
                where project=? and ref=?
                on conflict(project,ref) do update set state=excluded.state,due_at=excluded.due_at,
                    next_at=excluded.next_at,
                    notified=case when excluded.ref like 'TOOL:%' and excluded.state='PENDING'
                             and cw_inbox_task.state<>'PENDING' then false else cw_inbox_task.notified end
                """, event.item(), event.project(), event.ref());
        if (changed != 1) throw new IllegalArgumentException("Inconsistent inbox key");
    }
}
