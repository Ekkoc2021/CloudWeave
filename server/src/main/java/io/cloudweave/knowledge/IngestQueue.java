package io.cloudweave.knowledge;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Semaphore;

@Service
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.INGEST)
class IngestQueue {
    record Receipt(UUID id, String state) {}

    record Job(
            UUID id,
            String kb,
            String key,
            String title,
            String state,
            Integer chunks,
            String failure,
            Instant submitted) {}

    private record Work(
            UUID id,
            String project,
            String client,
            String actor,
            Instant authUntil,
            String kb,
            String key,
            String title,
            String ref,
            int size,
            int overlap,
            boolean pdf,
            byte[] bytes,
            long expected) {}

    private final Semaphore capacity = new Semaphore(1);
    private final JdbcTemplate db;
    private final Knowledge knowledge;
    private final Identities identities;
    private final Audit audit;
    private final boolean enabled;
    private final io.cloudweave.production.Drain drain;

    private final io.cloudweave.cluster.JobOutbox outbox;

    IngestQueue(io.cloudweave.cluster.JobOutbox outbox,
            JdbcTemplate db,
            Knowledge knowledge,
            Identities identities,
            Audit audit,
            io.cloudweave.production.Drain drain,
            @org.springframework.beans.factory.annotation.Value("${cw.worker-enabled:true}")
                    boolean enabled) {
        this.enabled = enabled;
        this.drain = drain;
        this.db = db;
        this.outbox = outbox;
        this.knowledge = knowledge;
        this.identities = identities;
        this.audit = audit;
    }

    @Transactional
    public Receipt enqueue(
            Actor a,
            String kb,
            String key,
            String title,
            String ref,
            int size,
            int overlap,
            boolean pdf,
            byte[] data) {
        a.manage();
        identities.fresh(a);
        Json.key(kb);
        Json.key(key);
        if (title.isBlank()
                || title.length() > 140
                || size < 200
                || size > 1600
                || overlap < 0
                || overlap > size / 4
                || data.length == 0
                || data.length > 1048576) throw Fault.invalid("检查标题、文件大小、段长和重叠范围");
        if (ref != null
                && !ref.isBlank()
                && !ref.matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}"))
            throw Fault.invalid("向量模型版本格式错误");
        var id = UUID.randomUUID();
        if (db.update(
                        """
insert into cw_ingest(id,project,client,actor,auth_until,kb,document_key,expected,title,embedding_ref,chunk_size,overlap_size,pdf,payload,state)
values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,'QUEUED') on conflict do nothing
""",
                        id,
                        a.project(),
                        a.client(),
                        a.user(),
                        a.validUntil() == null ? null : Timestamp.from(a.validUntil()),
                        kb,
                        key,
                        knowledge.current(a, kb, key),
                        title,
                        ref == null || ref.isBlank() ? null : ref,
                        size,
                        overlap,
                        pdf,
                        data)
                != 1) throw Fault.conflict("该文档已有任务");
        outbox.append(id, io.cloudweave.cluster.JobSignal.Kind.INGEST);
        audit.record(a, "document.queued", id.toString());
        return new Receipt(id, "QUEUED");
    }

    List<Job> list(Actor a) {
        a.manage();
        return db.query(
                "select id,kb,document_key,title,state,chunks,failure,submitted from cw_ingest"
                        + " where project=? order by submitted desc limit 100",
                (r, i) ->
                        new Job(
                                r.getObject(1, UUID.class),
                                r.getString(2),
                                r.getString(3),
                                r.getString(4),
                                r.getString(5),
                                r.getObject(6, Integer.class),
                                r.getString(7),
                                r.getTimestamp(8).toInstant()),
                a.project());
    }

    @org.springframework.context.event.EventListener
    public void wake(io.cloudweave.cluster.JobSignal hint) {
        if (hint.kind() == io.cloudweave.cluster.JobSignal.Kind.INGEST) poll();
    }

    @Scheduled(fixedDelayString = "${cw.ingest-poll-ms:1000}")
    public void poll() {
        if (!enabled || !drain.accepting()) return;
        db.update(
                "update cw_ingest set"
                    + " state='FAILED',failure='TIMEOUT',payload=null,finished=clock_timestamp()"
                    + " where state in ('QUEUED','PROCESSING') and deadline<=clock_timestamp()");
        if (!capacity.tryAcquire()) return;
        try {
            var jobs =
                    db.query(
                            """
update cw_ingest set state='PROCESSING' where id=(
select id from cw_ingest where state='QUEUED' and deadline>clock_timestamp()
order by submitted for update skip locked limit 1) returning *
""",
                            (r, i) -> {
                                var expiry = r.getTimestamp("auth_until");
                                return new Work(
                                        r.getObject("id", UUID.class),
                                        r.getString("project"),
                                        r.getString("client"),
                                        r.getString("actor"),
                                        expiry == null ? null : expiry.toInstant(),
                                        r.getString("kb"),
                                        r.getString("document_key"),
                                        r.getString("title"),
                                        r.getString("embedding_ref"),
                                        r.getInt("chunk_size"),
                                        r.getInt("overlap_size"),
                                        r.getBoolean("pdf"),
                                        r.getBytes("payload"),
                                        r.getLong("expected"));
                            });
            if (jobs.isEmpty()) {
                capacity.release();
                return;
            }
            Thread.startVirtualThread(() -> run(jobs.getFirst()));
        } catch (RuntimeException ex) {
            capacity.release();
            throw ex;
        }
    }

    private void run(Work job) {
        try {
            var a = identities.resolve(job.project(), job.client(), job.actor(), job.authUntil());
            a.manage();
            var parts = DocumentParser.parse(job.bytes(), job.pdf(), job.size(), job.overlap());
            knowledge.index(
                    a,
                    job.kb(),
                    job.key(),
                    job.title(),
                    parts,
                    job.ref(),
                    job.expected(),
                    job.id());
        } catch (RuntimeException e) {
            db.update(
                    "update cw_ingest set"
                        + " state='FAILED',failure=?,payload=null,finished=clock_timestamp() where"
                        + " id=? and state='PROCESSING'",
                    e instanceof Fault f ? f.code : "INGEST_FAILED",
                    job.id());
        } finally {
            capacity.release();
        }
    }
}
