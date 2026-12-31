package io.cloudweave.runtime;

import io.cloudweave.cluster.OnlineStore;
import io.cloudweave.common.Fault;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/** Archive completed answer pages only. Never ship reasoning, credentials or a live partial answer. */
@Component
@ConditionalOnProperty(name = "cw.online.enabled", havingValue = "true")
final class AnswerArchive implements RunStore.EventBodies {
    private static final int BATCH = 100;
    private final JdbcTemplate control;
    private final OnlineStore online;
    private final TransactionTemplate primary;

    AnswerArchive(JdbcTemplate control, OnlineStore online, PlatformTransactionManager manager) {
        this.control = control;
        this.online = online;
        this.primary = new TransactionTemplate(manager);
        this.primary.setTimeout(8);
    }

    void maintain() {
        try {
            primary.executeWithoutResult(status -> erase());
            primary.executeWithoutResult(status -> move());
        } catch (RuntimeException retry) {
            LoggerFactory.getLogger(AnswerArchive.class).warn("Answer maintenance deferred: {}",
                    retry.getClass().getSimpleName());
        }
    }

    private void erase() {
        var ids = control.queryForList("""
                delete from cw_online_guard.cw_event_erasure where run_id in
                (select run_id from cw_online_guard.cw_event_erasure order by run_id limit 32)
                returning run_id
                """, UUID.class);
        if (!ids.isEmpty()) online.transaction(() -> online.jdbc().batchUpdate(
                "delete from online.cw_event_body where run_id=?", ids, ids.size(),
                (s, id) -> s.setObject(1, id)));
    }

    private void move() {
        var candidates = control.queryForList("""
                select r.id from cw_event e join cw_run r on r.id=e.run_id
                where e.kind='answer.delta' and not jsonb_exists(e.data,'_cw_online_v1')
                  and r.status in ('completed','failed','cancelled') and r.forgotten_at is null
                order by e.run_id,e.seq limit 1 for update of r skip locked
                """, UUID.class);
        if (candidates.isEmpty()) return;
        var run = candidates.getFirst();
        var batch = control.query("""
                select seq,kind,data from cw_event where run_id=? and kind='answer.delta'
                  and not jsonb_exists(data,'_cw_online_v1') order by seq limit ?
                """, (r,n) -> new Run.Event(r.getInt(1), r.getString(2), r.getString(3)), run, BATCH);
        if (batch.isEmpty()) return;

        // A control rollback may leave a copy. The same key must still match the original.
        online.transaction(() -> {
            online.jdbc().batchUpdate("""
                    insert into online.cw_event_body(run_id,seq,payload)
                    values(?,?,?::jsonb) on conflict do nothing
                    """, batch, BATCH, (s, e) -> {
                s.setObject(1, run);
                s.setInt(2, e.seq());
                s.setString(3, e.data());
            });
            var stored = bodies(run, batch);
            if (batch.stream().anyMatch(e -> !e.data().equals(stored.get(e.seq())))) {
                throw new IllegalStateException("Online answer mismatch");
            }
            return null;
        });
        int moved = control.queryForObject("""
                select count(*) from (select seq,data from cw_event
                  where run_id=? and kind='answer.delta' and not jsonb_exists(data,'_cw_online_v1')
                  and seq between ? and ?) page
                where cw_online_guard.archive_event(?,page.seq,page.data)
                """, Integer.class, run, batch.getFirst().seq(), batch.getLast().seq(), run);
        if (moved != batch.size()) throw new IllegalStateException("Archive changed concurrently");
    }

    private Map<Integer,String> bodies(UUID run, List<Run.Event> page) {
        Map<Integer,String> values = new HashMap<>();
        online.jdbc().query("""
                select seq,payload from online.cw_event_body where run_id=? and seq between ? and ?
                """, row -> { values.put(row.getInt(1), row.getString(2)); },
                run, page.getFirst().seq(), page.getLast().seq());
        return values;
    }

    @Override
    public void hydrate(UUID run, List<Run.Event> page) {
        Map<Integer,String> values = null;
        for (int i = 0; i < page.size(); i++) {
            var event = page.get(i);
            if (!"answer.delta".equals(event.kind()) || !"{\"_cw_online_v1\": true}".equals(event.data())) continue;
            if (values == null) values = bodies(run, page);
            var data = values.get(event.seq());
            if (data == null) throw new Fault(503, "ANSWER_UNAVAILABLE", "历史回答暂时不可读");
            page.set(i, new Run.Event(event.seq(), event.kind(), data));
        }
    }
}
