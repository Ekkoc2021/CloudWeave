package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.BlindScoring.*;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class BlindScoringTest {
    @Test
    void allPairsAndCutoffs() {
        for (int cut = 2; cut <= 5; cut++)
            for (int gap = 0; gap <= 3; gap++)
                for (int a = 1; a <= 5; a++)
                    for (int b = 1; b <= 5; b++) {
                        var policy = new Policy(cut, gap).checked();
                        boolean conflict =
                                (Math.min(a, b) < cut && Math.max(a, b) >= cut)
                                        || Math.abs(a - b) > gap;
                        var report =
                                summarize(
                                        policy,
                                        Map.of("q", a),
                                        Map.of("q", b),
                                        conflict ? Map.of("q", 3) : Map.of());
                        assertEquals(conflict ? 1 : 0, report.disputed());
                        assertEquals(conflict ? 3 : (a + b) / 2.0, report.results().get(0).score());
                        assertEquals(a == b ? 1 : 0, report.exactAgreement());
                        assertEquals(Math.abs(a - b), report.meanAbsoluteGap());
                    }
    }

    @Test
    void noMissingOrExtraDecision() {
        var p = new Policy(4, 2);
        var a = Map.of("q", 3);
        assertThrows(Fault.class, () -> summarize(p, a, Map.of("q", 4), Map.of()));
        assertThrows(Fault.class, () -> summarize(p, a, a, a));
        assertThrows(Fault.class, () -> disputed(p, a, Map.of("r", 4)));
        assertThrows(Fault.class, () -> new Policy(1, 0).checked());
        assertThrows(Fault.class, () -> new Policy(4, 4).checked());
    }

    @Test
    void ballotsAreCompleteAndPrivate() {
        var ids = List.of("1", "2");
        var tickets = shuffle(ids);
        var marks = tickets.stream().map(t -> new Mark(t.ticket(), 4)).toList();
        assertEquals(Map.of("1", 4, "2", 4), decode(tickets, marks));
        assertThrows(Fault.class, () -> decode(shuffle(ids), marks));
        assertThrows(Fault.class, () -> decode(tickets, List.of(marks.get(0), marks.get(0))));
        assertThrows(Fault.class, () -> decode(tickets, List.of(marks.get(0))));
        assertThrows(
                Fault.class,
                () -> decode(tickets, List.of(marks.get(0), new Mark(marks.get(1).ticket(), 6))));
    }
}
