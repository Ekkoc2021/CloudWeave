package io.cloudweave.knowledge;

import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.model.*;
import io.cloudweave.runtime.Run;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

@Service
public class Knowledge {
    public record Source(
            String sourceId,
            String title,
            String locator,
            String indexVersion,
            String excerpt,
            String kb,
            String documentKey) {
        public Run.Citation citation() {
            return new Run.Citation(sourceId, title, locator, indexVersion);
        }
    }

    public record Indexed(String kb, long revision, int chunks) {}

    private final ModelDirectory directory;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Audit audit;
    private final Json json;
    private final Identities identities;
    private final HotQueries cache;
    private final LibraryBudget budget;
    private final io.cloudweave.governance.InferenceMeter meter;

    Knowledge(
            ModelDirectory directory,
            JdbcTemplate db,
            TransactionTemplate tx,
            Audit audit,
            Json json,
            Identities identities,
            HotQueries cache,
            LibraryBudget budget,
            io.cloudweave.governance.InferenceMeter meter) {
        this.meter = meter;
        this.directory = directory;
        this.db = db;
        this.tx = tx;
        this.audit = audit;
        this.json = json;
        this.identities = identities;
        this.cache = cache;
        this.budget = budget;
    }

    public Indexed ingest(
            Actor actor,
            String kb,
            String key,
            String title,
            String text,
            String embeddingRef,
            int size,
            int overlap) {
        return index(
                actor,
                kb,
                key,
                title,
                TextIndex.split(text, size, overlap),
                embeddingRef,
                null,
                null);
    }

    Indexed index(
            Actor actor,
            String kb,
            String key,
            String title,
            List<String> parts,
            String embeddingRef,
            Long expected,
            UUID job) {
        actor.manage();
        Json.key(kb);
        Json.key(key);
        identities.fresh(actor);
        String project = actor.project();
        var existing = indexes(actor, kb);
        if (!existing.isEmpty()
                && embeddingRef != null
                && !Objects.equals(existing.getFirst().embeddingRef(), embeddingRef))
            throw Fault.conflict("知识库已锁定向量模型版本，切换请新建库");
        String ref = existing.isEmpty() ? embeddingRef : existing.getFirst().embeddingRef();
        var target = directory.target(actor, ref, ModelProfile.Kind.EMBEDDING);
        var models = target.client();
        String model = models.embeddingModel();
        // Do not hold a JDBC connection while waiting on external inference.
        budget.beforeIndex(project, kb, key, parts);
        var vectors = new ArrayList<String>();
        for (String part : parts) {
            identities.fresh(actor);
            if (job != null
                    && !Boolean.TRUE.equals(
                            db.queryForObject(
                                    "select exists(select 1 from cw_ingest where id=? and"
                                            + " state='PROCESSING' and deadline>clock_timestamp())",
                                    Boolean.class,
                                    job))) throw Fault.conflict("解析任务已过期");
            vectors.add(Arrays.toString(meter.embed(actor, null, "INDEX", target, part)));
        }
        var indexed =
                tx.execute(
                        status -> {
                            budget.beforeCommit(project, kb, key, parts);
                            db.update(
                                    "insert into cw_kb(project,kb,model,embedding_ref)"
                                            + " values(?,?,?,?) on conflict do nothing",
                                    project,
                                    kb,
                                    model,
                                    ref);
                            var revisions =
                                    db.queryForList(
                                            """
update cw_kb set revision=revision+1 where project=? and kb=? and model=? and embedding_ref is not distinct from ? returning revision
""",
                                            Long.class,
                                            project,
                                            kb,
                                            model,
                                            ref);
                            if (revisions.isEmpty()) throw Fault.conflict("嵌入模型已变化，请另建索引");
                            long revision = revisions.getFirst();
                            identities.fresh(actor);
                            if (expected != null && current(actor, kb, key) != expected)
                                throw Fault.conflict("文档已更新，旧任务不能覆盖");
                            if (job != null
                                    && db.update(
                                                    "update cw_ingest set"
                                                        + " state='DONE',payload=null,finished=clock_timestamp(),chunks=?"
                                                        + " where id=? and state='PROCESSING' and"
                                                        + " deadline>clock_timestamp()",
                                                    parts.size(),
                                                    job)
                                            != 1) throw Fault.conflict("解析任务已过期");
                            db.update(
                                    "update cw_chunk set active=false where project=? and kb=? and"
                                            + " document_key=? and active",
                                    project,
                                    kb,
                                    key);
                            for (int i = 0; i < parts.size(); i++) {
                                String part = parts.get(i);
                                db.update(
                                        """
insert into cw_chunk(id,project,kb,document_key,title,locator,content,embedding,keywords,revision)
values(?,?,?,?,?,?,?,?::vector,to_tsvector('simple',?),?)
""",
                                        UUID.randomUUID(),
                                        project,
                                        kb,
                                        key,
                                        title,
                                        "第 " + (i + 1) + " 段",
                                        part,
                                        vectors.get(i),
                                        String.join(" ", TextIndex.keywords(title + " " + part)),
                                        revision);
                            }
                            audit.record(
                                    actor, "document.indexed", kb + "/" + key + "/" + revision);
                            return new Indexed(kb, revision, parts.size());
                        });
        cache.evict(project, kb);
        return indexed;
    }

    public record Index(String kb, String model, String embeddingRef, long revision) {}

    public List<Index> list(Actor actor) {
        actor.manage();
        return indexes(actor, (String) null);
    }

    private List<Index> indexes(Actor actor, String kb) {
        return db.query(
                "select kb,model,embedding_ref,revision from cw_kb where project=? and"
                        + " kb=coalesce(?,kb) order by kb",
                (r, i) -> new Index(r.getString(1), r.getString(2), r.getString(3), r.getLong(4)),
                actor.project(),
                kb);
    }

    List<Index> indexes(Actor actor, List<String> bases) {
        for (String kb : bases) if (!actor.canRead(kb)) throw Fault.missing();
        var rows =
                db.query(
                        "select kb,model,embedding_ref,revision from cw_kb where project=? and"
                                + " jsonb_exists(?::jsonb,kb) order by kb",
                        (rs, i) ->
                                new Index(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getLong(4)),
                        actor.project(),
                        json.write(bases));
        if (rows.size() != bases.size()) throw Fault.missing();
        return rows;
    }

    ModelDirectory.Target model(Actor a, Index index) {
        var model = directory.target(a, index.embeddingRef(), ModelProfile.Kind.EMBEDDING);
        if (!model.client().embeddingModel().equals(index.model()))
            throw Fault.conflict("向量模型与索引不匹配");
        return model;
    }

    record Document(String kb, String key, String title, long revision, int chunks) {}

    List<Document> documents(Actor a) {
        a.manage();
        return db.query(
                """
select kb,document_key,title,revision,count(*) from cw_chunk where project=? and active
group by kb,document_key,title,revision order by kb,document_key
""",
                (r, i) ->
                        new Document(
                                r.getString(1),
                                r.getString(2),
                                r.getString(3),
                                r.getLong(4),
                                r.getInt(5)),
                a.project());
    }

    long current(Actor a, String kb, String key) {
        return db.queryForObject(
                "select coalesce(max(revision),0) from cw_chunk where project=? and kb=? and"
                        + " document_key=? and active",
                Long.class,
                a.project(),
                kb,
                key);
    }

    void delete(Actor a, String kb, String key, long expected) {
        a.manage();
        tx.executeWithoutResult(
                status -> {
                    identities.fresh(a);
                    if (db.update(
                                    "update cw_kb set revision=revision+1 where project=? and kb=?",
                                    a.project(),
                                    kb)
                            == 0) throw Fault.missing();
                    if (expected <= 0 || current(a, kb, key) != expected)
                        throw Fault.conflict("文档版本已变化");
                    db.update(
                            "delete from cw_chunk where project=? and kb=? and document_key=?",
                            a.project(),
                            kb,
                            key);
                    audit.record(a, "document.deleted", kb + "/" + key + "@" + expected);
                });
        cache.evict(a.project(), kb);
    }

    public Source citedSource(Actor a, UUID id) {
        if (a.channel() == io.cloudweave.identity.MemberProfile.Channel.DELEGATED
                && !Boolean.TRUE.equals(
                        db.queryForObject(
                                """
select exists(select 1 from cw_run where project=? and client=? and actor=? and status='completed'
and citations @> jsonb_build_array(jsonb_build_object('sourceId',?::text)))
""",
                                Boolean.class,
                                a.project(),
                                a.client(),
                                a.user(),
                                id.toString()))) throw Fault.missing();
        return source(a, id);
    }

    public interface SourceLookup {
        Source source(Actor actor, UUID id);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SourceLookup lookup;

    public Source source(Actor actor, UUID id) {
        if (lookup != null) return lookup.source(actor, id);
        identities.fresh(actor);
        return db
                .query(
                        "select kb,title,locator,revision,content,document_key from cw_chunk where"
                                + " project=? and id=? and active",
                        (rs, i) -> {
                            if (!actor.canReadDocument(rs.getString(1), rs.getString(6)))
                                throw Fault.missing();
                            return new Source(
                                    id.toString(),
                                    rs.getString(2),
                                    rs.getString(3),
                                    "v" + rs.getLong(4),
                                    rs.getString(5),
                                    rs.getString(1),
                                    rs.getString(6));
                        },
                        actor.project(),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }
}
