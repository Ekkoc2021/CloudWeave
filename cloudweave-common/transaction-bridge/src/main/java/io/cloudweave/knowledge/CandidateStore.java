package io.cloudweave.knowledge;

import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;

/**
 * Filter once before either LIMIT, including degraded paths. A missing vector or term set disables
 * that branch.
 */
@Repository
class CandidateStore {
    private final JdbcTemplate db;
    private final Json json;

    CandidateStore(JdbcTemplate db, Json json) {
        this.db = db;
        this.json = json;
    }

    private static final String QUERY =
            """
with input as materialized (
  select ?::vector as needle,to_tsquery('simple',?) as terms
), scoped as materialized (
  select id,kb,document_key,locator,
         1-(embedding <=> input.needle) as similarity,
         case when keywords @@ input.terms then ts_rank_cd(keywords,input.terms) else 0 end as lexical
    from cw_chunk cross join input
   where project=? and active and jsonb_exists(?::jsonb,kb)
     and (? or jsonb_exists(?::jsonb,kb||'/'||document_key))
), ranks as (
  (select id,row_number() over(order by similarity desc,kb,document_key,length(locator),locator,id) as vr,0 as lr
   from scoped where similarity>=? order by similarity desc,kb,document_key,length(locator),locator,id limit ?)
  union all
  (select id,0 as vr,row_number() over(order by lexical desc,kb,document_key,length(locator),locator,id) as lr
   from scoped where lexical>0 order by lexical desc,kb,document_key,length(locator),locator,id limit ?)
), merged as (select id,max(vr) vr,max(lr) lr from ranks group by id)
select s.id,s.kb,s.document_key,s.title,s.locator,s.revision,s.content,m.lr,m.vr
from merged m join cw_chunk s on s.id=m.id
""";

    // Let the GIN index discard non-matches before ranking. Scope remains inside LIMIT.
    private static final String TERMS =
            """
with best as materialized (
 select id,kb,document_key,locator,ts_rank_cd(keywords,q) as score
 from cw_chunk cross join to_tsquery('simple',?) q
 where project=? and active and jsonb_exists(?::jsonb,kb)
 and (? or jsonb_exists(?::jsonb,kb||'/'||document_key))
 and keywords @@ q
 order by score desc,kb,document_key,length(locator),locator,id limit ?
)
select c.id,c.kb,c.document_key,c.title,c.locator,c.revision,c.content,
 row_number() over(order by b.score desc,b.kb,b.document_key,length(b.locator),b.locator,b.id) lr,0 vr
from best b join cw_chunk c on c.id=b.id where b.score>0
""";

    // Vector scans check every row. Convert the ACL to a JSON object for indexed membership.
    // Keyword queries use the smaller array payload after GIN narrows the candidate set.
    private String documentScope(Actor actor) {
        if (actor.fullLibrary()) return "{}";
        var documents = new HashMap<String, Boolean>();
        for (String path : actor.rights().documents()) documents.put(path, true);
        return json.write(documents);
    }

    List<Ranking.Hit> recall(
            Actor actor,
            List<String> bases,
            String query,
            String vector,
            RetrievalProfile p,
            boolean keyword) {
        var terms =
                keyword ? TextIndex.keywords(query).stream().limit(64).toList() : List.<String>of();
        org.springframework.jdbc.core.RowMapper<Ranking.Hit> mapper =
                (rs, i) ->
                        new Ranking.Hit(
                                new Knowledge.Source(
                                        rs.getString("id"),
                                        rs.getString("title"),
                                        rs.getString("locator"),
                                        "v" + rs.getLong("revision"),
                                        rs.getString("content"),
                                        rs.getString("kb"),
                                        rs.getString("document_key")),
                                rs.getInt("lr"),
                                rs.getInt("vr"));
        if (vector == null) {
            if (terms.isEmpty()) return List.of();
            return db.query(
                    TERMS,
                    mapper,
                    String.join(" | ", terms),
                    actor.project(),
                    json.write(bases),
                    actor.fullLibrary(),
                    json.write(actor.rights().documents()),
                    p.recallK());
        }
        return db.query(
                QUERY,
                mapper,
                vector,
                terms.isEmpty() ? null : String.join(" | ", terms),
                actor.project(),
                json.write(bases),
                actor.fullLibrary(),
                documentScope(actor),
                p.minSimilarity(),
                p.recallK(),
                p.recallK());
    }
}
