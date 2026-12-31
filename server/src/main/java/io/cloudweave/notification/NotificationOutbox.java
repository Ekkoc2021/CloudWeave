package io.cloudweave.notification;

import io.cloudweave.common.Fault;
import io.cloudweave.notification.NotificationGateway.Event;
import io.cloudweave.notification.NotificationGateway.Outcome;
import io.cloudweave.production.Drain;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * One atomic SQL statement claims a lease, another conditionally completes it. No lock spans HTTP.
 */
@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.OPERATIONS)
final class NotificationOutbox {
    record Attempt(
            long id,
            Event event,
            String dedup,
            String destination,
            int attempts,
            int cycle,
            boolean expired) {}

    private final JdbcTemplate db;
    private final NotificationSettings settings;
    private final NotificationGateway gateway;
    private final RecipientGate recipients;
    private final ObjectProvider<DeliveryPolicy> policy;
    private final Drain drain;
    private final MeterRegistry meter;
    private final boolean worker;
    private final String projects;

    NotificationOutbox(
            JdbcTemplate db,
            NotificationSettings settings,
            NotificationGateway gateway,
            RecipientGate recipients,
            ObjectProvider<DeliveryPolicy> policy,
            Drain drain,
            MeterRegistry meter,
            @Value("${cw.worker-enabled:true}") boolean worker) {
        this.db = db;
        this.settings = settings;
        this.gateway = gateway;
        this.recipients = recipients;
        this.policy = policy;
        this.drain = drain;
        this.meter = meter;
        this.worker = worker;
        this.projects =
                settings.webhooks().stream()
                        .map(NotificationSettings.Webhook::project)
                        .collect(java.util.stream.Collectors.joining(","));
    }

    @Scheduled(fixedDelay = 500)
    void poll() {
        if (!worker || !settings.enabled()) return;
        long start = System.nanoTime();
        for (int i = 0; i < 12 && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2); i++) {
            if (!drain.acquire()) return;
            try {
                var attempt = claim();
                if (attempt == null) return;
                var result = dispatch(attempt);
                boolean accepted = finish(attempt, result);
                meter.counter(
                                "cw.notification.delivery",
                                "outcome",
                                accepted ? result.name() : "STALE")
                        .increment();
            } finally {
                drain.release();
            }
        }
    }

    Attempt claim() {
        return db
                .query(
                        """
with candidate as (
    select id from cw_notification where state in ('PENDING','SENDING')
      and project = any(string_to_array(?,','))
      and available_at<=statement_timestamp()
    order by available_at,id limit 1 for update skip locked
)
update cw_notification n set state='SENDING', attempts=attempts+1,
    cycle_attempts=cycle_attempts+1,available_at=clock_timestamp()+interval '30 seconds'
from candidate where n.id=candidate.id
returning n.*, n.created_at<=clock_timestamp()-?*interval '1 day' as expired
""",
                        (r, n) ->
                                new Attempt(
                                        r.getLong("id"),
                                        new Event(
                                                r.getObject("event_id", UUID.class),
                                                r.getString("project"),
                                                r.getString("recipient"),
                                                r.getString("kind"),
                                                r.getString("ref"),
                                                r.getTimestamp("created_at").toInstant()),
                                        r.getString("dedup"),
                                        r.getString("destination"),
                                        r.getInt("attempts"),
                                        r.getInt("cycle_attempts"),
                                        r.getBoolean("expired")),
                        projects,
                        settings.retentionDays())
                .stream()
                .findFirst()
                .orElse(null);
    }

    Outcome dispatch(Attempt a) {
        if (a.expired()) return Outcome.EXPIRED;
        if (a.cycle() > settings.maxAttempts()) return Outcome.LEASE_EXHAUSTED;
        var e = a.event();
        var hook = settings.route(e.project());
        if (hook.isEmpty() || !hook.get().routeId().equals(a.destination()))
            return Outcome.ROUTE_CHANGED;
        try {
            if (!recipients.active(e.project(), e.recipient())) return Outcome.RECIPIENT_BLOCKED;
            var rule = policy.getIfAvailable();
            if (rule != null
                    && !rule.current(e.project(), e.recipient(), e.kind(), e.ref(), a.dedup())) {
                return Outcome.OBSOLETE;
            }
        } catch (Fault failed) {
            return failed.status >= 500 || failed.status == 429
                    ? Outcome.UNAVAILABLE
                    : Outcome.OBSOLETE;
        } catch (DataAccessException | TransactionException unavailable) {
            return Outcome.UNAVAILABLE;
        }
        return gateway.deliver(hook.get(), e);
    }

    boolean finish(Attempt a, Outcome outcome) {
        boolean retry = outcome.retryable && a.cycle() < settings.maxAttempts();
        boolean delivered = outcome == Outcome.DELIVERED;
        String state =
                switch (outcome) {
                    case DELIVERED -> "DELIVERED";
                    case OBSOLETE, RECIPIENT_BLOCKED, EXPIRED -> "SKIPPED";
                    default -> retry ? "PENDING" : "DEAD";
                };
        return db.update(
                        """
                        update cw_notification set state=?,last_error=?,
                            available_at=clock_timestamp()+?*interval '1 second',
                            finished_at=case when ? then null else clock_timestamp() end
                        where id=? and state='SENDING' and attempts=?
                        """,
                        state,
                        delivered ? null : outcome.name(),
                        settings.backoff(a.cycle()),
                        retry,
                        a.id(),
                        a.attempts())
                == 1;
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    void purge() {
        if (!worker || !drain.acquire()) return;
        try {
            db.update(
                    """
                    delete from cw_notification where id in (
                        select id from cw_notification
                        where created_at<statement_timestamp()-?*interval '1 day'
                          and (state<>'SENDING' or available_at<=statement_timestamp())
                        order by created_at,id limit 1000 for update skip locked)
                    """,
                    settings.retentionDays());
        } finally {
            drain.release();
        }
    }
}
