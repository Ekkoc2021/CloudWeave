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
with scoped as materialized (
  select id,kb,document_key,locator,
         1-(embedding <=> ?::vector) as similarity,ts_rank_cd(keywords,to_tsquery('simple',?)) as lexical
    from cw_chunk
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

    List<Ranking.Hit> recall(
            Actor actor,
            List<String> bases,
            String query,
            String vector,
            RetrievalProfile p,
            boolean keyword) {
        var terms =
                keyword ? TextIndex.keywords(query).stream().limit(64).toList() : List.<String>of();
        return db.query(
                QUERY,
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
                                rs.getInt("vr")),
                vector,
                terms.isEmpty() ? null : String.join(" | ", terms),
                actor.project(),
                json.write(bases),
                actor.fullLibrary(),
                json.write(actor.rights().documents()),
                p.minSimilarity(),
                p.recallK(),
                p.recallK());
    }
}
