package io.cloudweave.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Json;
import io.cloudweave.identity.*;
import io.cloudweave.identity.MemberProfile.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/** Explicit -Dtest=RetrievalScaleIT only. Session-local fixtures, never writes a real chunk. */
class RetrievalScaleIT {
    private static final int DOCS = 320;
    private static final int VISIBLE = 300;
    private static final int PARTS = 100;
    private static final int SIZE = 1024;
    private static final String KB = "manual";
    private static final RetrievalProfile PROFILE = RetrievalProfile.legacy(.68);
    private static final List<String> MODES = List.of("KEYWORD", "VECTOR", "HYBRID", "RERANK");

    // A controlled bilingual synonym channel. A paraphrase has the same topic but no literal code.
    // The last block deliberately folds locations together, producing semantic collisions.
    static String vector(int part, int doc) {
        float[] a = new float[SIZE];
        a[part] = 1;
        a[128 + doc % 64] = 1;
        return Arrays.toString(a);
    }

    static String code(int doc, int part) {
        return "wo" + doc + "x" + part;
    }

    record Query(String kind, String text, String embedding, String target) {}

    static Query query(int i) {
        int doc = 1 + (i * 97) % VISIBLE, part = (i * 43) % PARTS;
        String code = code(doc, part);
        String region = "site" + doc;
        String topic = "fault" + part;
        return switch (i % 5) {
            case 0 -> new Query("code", code, vector((part + 1) % PARTS, doc), code);
            case 1 -> new Query("synonym", region + " failure" + part, vector(part, doc), code);
            case 2 -> new Query("combined", region + " " + topic, vector(part, doc), code);
            case 3 -> new Query("ambiguous", topic + " " + code, vector(part, doc), code);
            default -> new Query("denied", "wo319x" + part, vector(110, doc), null);
        };
    }

    // A reproducible rule baseline, never trained or scored with the target key.
    static List<Knowledge.Source> rerank(List<Knowledge.Source> pool, String text) {
        var terms = TextIndex.keywords(text.replace("failure", "fault"));
        var scores = new ArrayList<Reranker.Score>();
        for (int i = 0; i < pool.size(); i++) {
            var words = Set.copyOf(TextIndex.keywords(pool.get(i).excerpt()));
            long n = terms.stream().filter(words::contains).count();
            scores.add(new Reranker.Score(i, n / (double) terms.size()));
        }
        scores.sort(Comparator.comparingDouble(Reranker.Score::relevance).reversed());
        return Ranking.reorder(pool, new Reranker.Result(scores, 0), .75);
    }

    static void populate(JdbcTemplate db) {
        db.execute(
                """
create temporary table cw_chunk(id int primary key,kb text,document_key text,locator text,
project text,active boolean,embedding vector(1024),keywords tsvector,title text,revision bigint,content text)
""");
        db.execute(
                """
                insert into pg_temp.cw_chunk
                select d*100+p,'manual','d'||d,p::text,'lab',true,
                (array_fill(0::real,array[p])||array[1::real]||
                array_fill(0::real,array[127+(d%64)-p])||array[1::real]||
                array_fill(0::real,array[895-(d%64)]))::vector,
                to_tsvector('simple',body),'wo'||d||'x'||p,1,body
                from generate_series(1,320) d,generate_series(0,99) p,
                lateral (select 'site'||d||' fault'||p||' wo'||d||'x'||p as body) a
                """);
        db.execute("create index on pg_temp.cw_chunk using gin(keywords)");
        db.execute("analyze pg_temp.cw_chunk");
        assertEquals(
                DOCS * PARTS,
                db.queryForObject("select count(*) from pg_temp.cw_chunk", Integer.class));
    }

    record Row(int sample, String kind, String mode, int rank, int returned, long micros) {}

    @Test
    void runScale() throws Exception {
        String url = Objects.requireNonNull(System.getenv("CW_DB_URL"));
        assertTrue(url.endsWith("/cw17_build"), "use a disposable cw17_build database");
        var json = new ObjectMapper();
        var docs =
                IntStream.rangeClosed(1, VISIBLE)
                        .mapToObj(d -> KB + "/d" + d)
                        .collect(Collectors.toSet());
        var actor =
                new Actor(
                        "lab",
                        "key",
                        "test",
                        false,
                        Set.of(),
                        Set.of(KB),
                        Role.VIEWER,
                        Channel.KEY,
                        false,
                        1,
                        null,
                        new Rights(Set.of(), docs, Set.of()));
        var rows = new ArrayList<Row>();
        try (var source =
                new SingleConnectionDataSource(
                        url,
                        System.getenv().getOrDefault("CW_DB_USER", "cloudweave"),
                        Objects.requireNonNull(System.getenv("CW_DB_PASSWORD")),
                        true)) {
            var db = new JdbcTemplate(source);
            populate(db);
            var store = new CandidateStore(db, new Json(json));
            for (int i = 0; i < 155; i++) {
                var q = query(i);
                for (int j = 0; j < 4; j++) {
                    var mode = MODES.get((j + i) % 4);
                    long start = System.nanoTime();
                    var hits =
                            store.recall(
                                    actor,
                                    List.of(KB),
                                    q.text,
                                    mode.equals("KEYWORD") ? null : q.embedding,
                                    PROFILE,
                                    !mode.equals("VECTOR"));
                    var pool = Ranking.fuse(hits, PROFILE);
                    if (mode.equals("RERANK")) pool = rerank(pool, q.text);
                    var top = pool.stream().limit(5).map(Knowledge.Source::title).toList();
                    long micros = (System.nanoTime() - start) / 1000;
                    for (var hit : hits)
                        assertTrue(
                                actor.canReadDocument(
                                        hit.source().kb(), hit.source().documentKey()));
                    if (q.target == null) assertTrue(top.isEmpty());
                    if (i >= 5)
                        rows.add(
                                new Row(
                                        i,
                                        q.kind,
                                        mode,
                                        q.target == null ? 0 : top.indexOf(q.target) + 1,
                                        top.size(),
                                        micros));
                }
            }
        }
        assertEquals(600, rows.size());
        assertTrue(rows.stream().filter(r -> r.mode.equals("RERANK") && r.rank == 1).count() > 80);
        json.writeValue(Path.of("target", "scale17.json").toFile(), rows);
    }
}
