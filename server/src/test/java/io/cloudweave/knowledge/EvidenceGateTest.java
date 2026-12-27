package io.cloudweave.knowledge;

import static io.cloudweave.knowledge.EvidenceGate.Reason.*;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class EvidenceGateTest {
    private final List<List<String>> topics = List.of(List.of("语音", "通话"), List.of("收费", "资费"));

    @Test
    void identitiesAreNormalizedWholeAndAllRequired() {
        var gate =
                new EvidenceGate(
                        new EvidencePolicy(true, 0, false, List.of()), "Ｘ７ 型号 OLT-21 报错 691");
        assertEquals(ACCEPT, gate.check("OLT-21 的 X7 板卡出现691"));
        for (String body :
                List.of("X70 OLT-21 691", "X7 OLT-210 691", "X7 OLT-21 1691", "X7 OLT-21"))
            assertEquals(IDENTIFIER, gate.check(body));
    }

    @Test
    void requireAllTriggeredTopicsInBody() {
        var policy = new EvidencePolicy(true, 0, true, topics);
        var gate = new EvidenceGate(policy, "怎么查语音资费");
        assertEquals(ACCEPT, gate.check("国际通话的收费规则"));
        assertEquals(MISSING_TOPIC, gate.check("流量收费"));
        assertEquals(UNKNOWN_TOPIC, new EvidenceGate(policy, "开通漫游").check("语音通话"));
        assertEquals(ACCEPT, new EvidenceGate(null, "开通漫游").check("无关"));
        assertThrows(
                RuntimeException.class,
                () -> new EvidencePolicy(true, 0, true, List.of(List.of("ab", "ＡＢ"))));
        assertThrows(RuntimeException.class, () -> new EvidencePolicy(true, 0, true, List.of()));
        assertThrows(
                RuntimeException.class,
                () -> new EvidencePolicy(true, Double.NaN, false, List.of()));
    }

    @Test
    void literalCoverageHasInclusiveBoundaryAndCannotBeMetByTitle() {
        var gate = new EvidenceGate(new EvidencePolicy(false, .5, false, List.of()), "光猫 断电");
        assertEquals(ACCEPT, gate.check("检查光猫"));
        var s = new Knowledge.Source("i", "光猫断电", "1", "v1", "电源损坏", "k", "doc");
        var result = gate.filter(List.of(new Ranking.Hit(s, 1, 1)));
        assertEquals(Map.of(COVERAGE, 1), result.rejected());
        assertTrue(result.hits().isEmpty());
    }
}
