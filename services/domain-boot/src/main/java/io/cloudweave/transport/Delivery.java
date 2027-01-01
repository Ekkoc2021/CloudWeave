package io.cloudweave.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Persist in the source transaction. A crash after sending can cause a duplicate, so receivers
 * must reject stale revisions and acknowledge repeated ones. Never accept a type from the wire. */
@Component
public final class Delivery {
    public interface Handler<T> {
        String topic();
        Class<T> type();
        void send(T value);
    }

    private final ObjectMapper json;
    private final JdbcTemplate db;
    private final TransactionTemplate isolated;
    private final ObjectProvider<Handler<?>> handlers;
    private final AtomicBoolean active = new AtomicBoolean();

    public Delivery(ObjectMapper json, JdbcTemplate db, PlatformTransactionManager tx,
                    ObjectProvider<Handler<?>> handlers) {
        this.json = json;
        this.db = db;
        this.handlers = handlers;
        isolated = new TransactionTemplate(tx);
        isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void enqueue(String topic, Object value) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Delivery requires a source transaction");
        var id = UUID.randomUUID();
        db.update("insert into cw_domain_outbox(event_id,topic,payload) values (?,?,?::jsonb)",
                id, topic, json.valueToTree(value).toString());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            public void afterCommit() {
                try {
                    attempt(id);
                } catch (RuntimeException unavailable) {
                    // The durable record remains eligible for the scheduled worker.
                    org.slf4j.LoggerFactory.getLogger(Delivery.class).warn("delivery delayed topic={} id={}", topic, id);
                }
            }
        });
    }

    @Scheduled(fixedDelayString = "${cw.delivery.delay-ms:2500}")
    public void retry() {
        if (handlers.stream().findAny().isEmpty() || !active.compareAndSet(false, true)) return;
        try {
            db.query("select event_id from cw_domain_outbox where retry_at<=now() order by retry_at,created_at limit 16",
                    (rs, i) -> rs.getObject(1, UUID.class)).forEach(this::attempt);
        } finally {
            active.set(false);
        }
    }

    private record Event(String topic, String payload) {}

    private void attempt(UUID id) {
        // Claim first. Never hold a row lock or database connection during a network retry.
        var event = isolated.execute(status -> db.query("""
                update cw_domain_outbox set attempts=attempts+1,
                   retry_at=clock_timestamp()+interval '1 second' * least(300,60+attempts*5)
                 where event_id=? and retry_at<=clock_timestamp() returning topic,payload
                """, (rs, i) -> new Event(rs.getString(1), rs.getString(2)), id)
                .stream().findFirst().orElse(null));
        if (event == null) return;
        try {
            var handler = handlers.stream().filter(h -> h.topic().equals(event.topic())).findFirst().orElseThrow();
            deliver(handler, event.payload());
            isolated.executeWithoutResult(tx -> db.update("delete from cw_domain_outbox where event_id=?", id));
        } catch (Exception failure) {
            org.slf4j.LoggerFactory.getLogger(Delivery.class).warn("delivery pending topic={} id={} cause={}",
                    event.topic(), id, failure.getClass().getSimpleName());
        }
    }

    private <T> void deliver(Handler<T> handler, String payload) throws java.io.IOException {
        handler.send(json.readValue(payload, handler.type()));
    }
}
