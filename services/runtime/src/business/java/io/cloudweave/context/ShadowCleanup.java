package io.cloudweave.context;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Persist intent before creating a remote session. Reconcile by ID, never replay a message. */
@Component
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.OPERATIONS)
class ShadowCleanup {
    private final JdbcTemplate db;
    private final VikingClient client;
    private final boolean enabled;
    private final AtomicBoolean running = new AtomicBoolean();

    ShadowCleanup(
            JdbcTemplate db,
            VikingClient client,
            @Value("${cw.worker-enabled:true}") boolean enabled) {
        this.db = db;
        this.client = client;
        this.enabled = enabled;
    }

    UUID reserve(UUID run, String project) {
        var id = UUID.randomUUID();
        db.update(
                "insert into cw_viking_cleanup(session_id,run_id,project,endpoint) values(?,?,?,?)",
                id,
                run,
                project,
                client.endpoint());
        return id;
    }

    boolean remove(UUID id, long deadline) {
        if (!client.erase(id, deadline)) return false;
        db.update("delete from cw_viking_cleanup where session_id=?", id);
        return true;
    }

    @Scheduled(fixedDelay = 10000)
    void reconcile() {
        if (!enabled || client.endpoint().isBlank() || !running.compareAndSet(false, true)) return;
        Thread.startVirtualThread(
                () -> {
                    try {
                        var jobs =
                                db.query(
                                        """
update cw_viking_cleanup set due_at=clock_timestamp()+interval '1 minute'
where session_id in (select session_id from cw_viking_cleanup where due_at<=clock_timestamp()
and endpoint=? order by due_at for update skip locked limit 10) returning session_id,project
""",
                                        (r, i) ->
                                                Map.entry(
                                                        r.getObject(1, UUID.class), r.getString(2)),
                                        client.endpoint());
                        for (var j : jobs)
                            if (client.allowed(j.getValue()))
                                remove(j.getKey(), System.nanoTime() + TimeUnit.SECONDS.toNanos(3));
                    } finally {
                        running.set(false);
                    }
                });
    }
}
