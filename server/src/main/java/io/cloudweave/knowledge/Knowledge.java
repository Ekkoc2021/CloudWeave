package io.cloudweave.knowledge;

import io.cloudweave.common.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.model.*;
import io.cloudweave.runtime.Run;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

@Service
public class Knowledge {
    public record Source(
            String sourceId, String title, String locator, String indexVersion, String excerpt) {
        public Run.Citation citation() {
            return new Run.Citation(sourceId, title, locator, indexVersion);
        }
    }

    public record Page(String indexVersion, List<Source> items) {}

    public record Indexed(String kb, long revision, int chunks) {}

    private final ModelDirectory directory;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Audit audit;
    private final Json json;
    private final Identities identities;
    private final double threshold;

    Knowledge(
            ModelDirectory directory,
            JdbcTemplate db,
            TransactionTemplate tx,
            Audit audit,
            Json json,
            Identities identities,
            @Value("${cw.semantic-threshold:0.48}") double threshold) {
        this.directory = directory;
        this.db = db;
        this.tx = tx;
        this.audit = audit;
        this.json = json;
        this.identities = identities;
        this.threshold = threshold;
    }

    public Indexed ingest(
            Actor actor, String kb, String key, String title, String text, String embeddingRef) {
        actor.manage();
        Json.key(kb);
        Json.key(key);
        var parts = TextIndex.split(text);
        String project = actor.project();
        var existing = indexes(actor, kb);
        if (!existing.isEmpty()
                && embeddingRef != null
                && !Objects.equals(existing.getFirst().embeddingRef(), embeddingRef))
            throw Fault.conflict("知识库已锁定向量模型版本，切换请新建库");
        String ref = existing.isEmpty() ? embeddingRef : existing.getFirst().embeddingRef();
        var models = directory.target(actor, ref, ModelProfile.Kind.EMBEDDING).client();
        String model = models.embeddingModel();
        // Do not hold a JDBC connection while waiting on external inference.
        var vectors = parts.stream().map(models::embed).map(Arrays::toString).toList();
        return tx.execute(
                status -> {
                    db.update(
                            "insert into cw_kb(project,kb,model,embedding_ref) values(?,?,?,?) on"
                                    + " conflict do nothing",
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
                    audit.record(actor, "document.indexed", kb + "/" + key + "/" + revision);
                    return new Indexed(kb, revision, parts.size());
                });
    }

    public record Index(String kb, String model, String embeddingRef, long revision) {}

    public List<Index> list(Actor actor) {
        actor.manage();
        return indexes(actor, null);
    }

    private List<Index> indexes(Actor actor, String kb) {
        return db.query(
                "select kb,model,embedding_ref,revision from cw_kb where project=? and"
                        + " kb=coalesce(?,kb) order by kb",
                (r, i) -> new Index(r.getString(1), r.getString(2), r.getString(3), r.getLong(4)),
                actor.project(),
                kb);
    }

    public ModelPort check(Actor actor, String kb) {
        if (!actor.canRead(kb)) throw Fault.missing();
        var index = indexes(actor, kb).stream().findFirst().orElseThrow(Fault::missing);
        var models =
                directory.target(actor, index.embeddingRef(), ModelProfile.Kind.EMBEDDING).client();
        if (!models.embeddingModel().equals(index.model())) throw Fault.conflict("向量模型与索引不匹配");
        return models;
    }

    // Scope precedes both candidate limits. Use ranks instead of comparing incomparable raw scores.
    private static final String SEARCH =
            """
           with scoped as materialized (
               select c.*, k.revision as kb_revision, 1-(embedding <=> ?::vector) as similarity,
                      ts_rank_cd(keywords,to_tsquery('simple',?)) as lexical
               from cw_chunk c join cw_kb k using(project,kb)
               where c.project=? and c.kb=? and c.active and k.model=?
and (? or jsonb_exists(?::jsonb,c.kb||'/'||c.document_key))
           ), candidates as (
               (select id, row_number() over(order by similarity desc,id) as position
                from scoped where similarity>=? order by similarity desc,id limit 40)
               union all
               (select id,row_number() over(order by lexical desc,id) as position
                from scoped where lexical>0 order by lexical desc,id limit 40)
           ), ranked as (
               select id,sum(1.0/(60+position)) as rrf from candidates group by id
           )
           select s.id,title,locator,revision,content,kb_revision
           from scoped s join ranked using(id) order by rrf desc,s.id limit ?
""";

    public Page search(Actor actor, String kb, String query, int topK) {
        return search(actor, kb, query, topK, null);
    }

    Page search(Actor actor, String kb, String query, int topK, Runnable onKeywordFallback) {
        identities.fresh(actor);
        var models = check(actor, kb);
        var terms = TextIndex.keywords(query).stream().limit(64).toList();
        String lexical = terms.isEmpty() ? "cwemptyquery" : String.join(" | ", terms);
        String vector;
        try {
            vector = Arrays.toString(models.embed(query));
        } catch (Fault error) {
            if (onKeywordFallback == null || !"EMBEDDING_FAILED".equals(error.code)) throw error;
            onKeywordFallback.run();
            // A NULL query vector gives NULL similarity and excludes all semantic candidates.
            vector = null;
        }
        identities.fresh(actor);
        return db.query(
                SEARCH,
                rs -> {
                    var sources = new ArrayList<Source>();
                    String version = null;
                    while (rs.next()) {
                        version = "v" + rs.getLong(6);
                        sources.add(
                                new Source(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        "v" + rs.getLong(4),
                                        rs.getString(5)));
                    }
                    if (version == null)
                        version =
                                "v"
                                        + db.queryForObject(
                                                "select revision from cw_kb where project=? and"
                                                        + " kb=?",
                                                Long.class,
                                                actor.project(),
                                                kb);
                    return new Page(version, List.copyOf(sources));
                },
                vector,
                lexical,
                actor.project(),
                kb,
                models.embeddingModel(),
                actor.fullLibrary(),
                json.write(actor.rights().documents()),
                threshold,
                topK);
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

    public Source source(Actor actor, UUID id) {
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
                                    rs.getString(5));
                        },
                        actor.project(),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }
}
