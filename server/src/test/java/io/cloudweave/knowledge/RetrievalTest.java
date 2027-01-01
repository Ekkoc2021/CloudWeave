package io.cloudweave.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;
import io.cloudweave.knowledge.KnowledgePort.Source;
import io.cloudweave.knowledge.Ranking.Hit;

import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.*;

class RetrievalTest {
    private static Source source(String id, String text) {
        return new Source(id, id, "§1", "v5", text, "kb", id);
    }

    private static RetrievalProfile plan(double weight) {
        return new RetrievalProfile(
                "demo",
                RetrievalProfile.Mode.HYBRID,
                List.of(),
                8,
                2,
                weight,
                .4,
                0,
                false,
                true,
                64,
                0,
                null);
    }

    @Test
    void fusedRankUsesBothPositionsThenAppliesLimit() {
        var a = source("a", "a");
        var b = source("b", "b");
        var c = source("c", "c");
        var hits = List.of(new Hit(b, 0, 1), new Hit(c, 2, 2), new Hit(a, 1, 0));
        assertEquals(2d / 62, hits.get(1).score(1), 1e-9);
        assertEquals(List.of(c, a), Ranking.fuse(hits, plan(1)));
        assertEquals(List.of(c, b), Ranking.fuse(hits, plan(1.5)));
    }

    @Test
    void equalRanksIgnoreInputOrderAndRandomSourceIds() {
        var first = new Source("z", "doc", "第 2 段", "v2", "test", "docs", "a");
        var last = new Source("a", "doc", "第 10 段", "v2", "test", "docs", "a");
        var hit1 = new Hit(first, 1, 2);
        var hit2 = new Hit(last, 2, 1);
        assertEquals(List.of(first, last), Ranking.fuse(List.of(hit2, hit1), plan(1)));
        assertEquals(List.of(first, last), Ranking.fuse(List.of(hit1, hit2), plan(1)));
    }

    @Test
    void reorderUsesOriginalSourceOnly() throws Exception {
        var mapper = new ObjectMapper();
        var result =
                DashScopeReranker.parse(
                        mapper.readTree(
                                """
{"output":{"results":[{"index":0,"relevance_score":0.1},{"index":1,"relevance_score":0.7,"document":"ignored"}]},"usage":{"total_tokens":41}}
"""),
                        2);
        var winner = source("b", "original");
        assertEquals(
                List.of(winner), Ranking.reorder(List.of(source("a", "text"), winner), result, .7));
        assertEquals(41, result.tokens());
    }

    @Test
    void malformedRankingsMustNotBePartiallyAccepted() {
        var mapper = new ObjectMapper();
        for (String item :
                List.of(
                        "{}",
                        "{\"index\":1,\"relevance_score\":0.1}",
                        "{\"index\":0,\"relevance_score\":1.01}",
                        "{\"index\":0,\"relevance_score\":\"0.2\"}",
                        "{\"index\":-1,\"relevance_score\":0}")) {
            assertThrows(
                    Fault.class,
                    () ->
                            DashScopeReranker.parse(
                                    mapper.readTree("{\"output\":{\"results\":[" + item + "]}}"),
                                    1));
        }
        assertThrows(
                Fault.class,
                () -> DashScopeReranker.parse(mapper.readTree("{\"output\":{\"results\":[]}}"), 1));
    }

    @Test
    void toolPromptListsOnlyCurrentEvidenceIds() {
        assertTrue(RagMode.toolGrounding(1).contains("仅有 [1]。"));
        assertTrue(RagMode.toolGrounding(3).contains("仅有 [1]、[2]、[3]。"));
        assertFalse(RagMode.toolGrounding(1).contains("[2]"));
        assertThrows(
                Fault.class,
                () -> RagMode.select("answer [2]", List.of(source("a", "x").citation())));
    }

    @Test
    void middleExcerptRetainsIdAndMatchedWindow() {
        var a = source("a", "first");
        var b = source("b", "second");
        var c = source("c", "📞".repeat(60) + "拨号错误" + "甲".repeat(100));
        var placed = EvidenceLayout.place(List.of(a, b, c), plan(1), "拨号错误");
        assertEquals(a, placed.getFirst());
        assertEquals(b, placed.getLast());
        var middle = placed.get(1);
        assertEquals(c.citation(), middle.citation());
        assertTrue(middle.excerpt().contains("拨号错误") && middle.excerpt().length() <= 64);
        assertEquals(List.of(a, b), EvidenceLayout.place(List.of(a, b), plan(1), "拨号"));
    }

    @Test
    void overlapIsBoundedAndRespectsSurrogates() {
        var cuts = TextIndex.split("a".repeat(199) + "📞" + "b".repeat(70), 200, 20);
        assertEquals("a".repeat(199), cuts.getFirst());
        assertTrue(cuts.getLast().startsWith("a".repeat(20) + "📞"));
        assertThrows(Fault.class, () -> TextIndex.split("a", 200, 51));
        assertThrows(Fault.class, () -> TextIndex.split("a".repeat(16000), 200, 50));
        assertThrows(
                Fault.class, () -> DocumentParser.parse(new byte[] {(byte) 0xff}, false, 850, 0));
    }

    @Test
    void pdfExtractsTextAndRejectsBlankPage() throws Exception {
        try (var pdf = new PDDocument()) {
            var page = new PDPage();
            pdf.addPage(page);
            var blank = new ByteArrayOutputStream();
            pdf.save(blank);
            assertThrows(
                    Fault.class, () -> DocumentParser.parse(blank.toByteArray(), true, 850, 0));
            try (var content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(24, 500);
                content.showText("INDEX MARK PDF");
                content.endText();
            }
            var bytes = new ByteArrayOutputStream();
            pdf.save(bytes);
            assertEquals(
                    List.of("INDEX MARK PDF"),
                    DocumentParser.parse(bytes.toByteArray(), true, 850, 0));
        }
    }
}
