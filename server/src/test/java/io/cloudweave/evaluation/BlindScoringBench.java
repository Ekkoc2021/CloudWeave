package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.BlindScoring.*;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.function.ToIntFunction;

/** Explicit benchmark of the closed-report path. No database, credentials, or free-text input. */
class BlindScoringBench {
    private static final int WARMUP = 24, ROUNDS = 36, REPORTS = 128;
    private static final List<String> ORDERS = List.of("ABC", "BCA", "CAB", "ACB", "CBA", "BAC");
    private static final List<Example> CASES = examples();
    private static final int[] DISPUTES = {40, 28, 24};
    private static final int[] PASS = {24, 22, 20};
    private volatile Report sink;

    private record Example(String id, int left, int right, int third) {
        boolean crosses() {
            return Math.min(left, right) < 4 && Math.max(left, right) >= 4;
        }

        boolean arbitrate(int gap) {
            return crosses() || Math.abs(left - right) > gap;
        }
    }

    private static List<Example> examples() {
        var cases = new ArrayList<Example>();
        for (int round = 0; round < 2; round++)
            for (int l = 1; l <= 5; l++)
                for (int r = 1; r <= 5; r++)
                    cases.add(new Example("q" + (100 + cases.size()), l, r, 3 + round));
        return List.copyOf(cases);
    }

    private record Ballot(List<Ticket> tickets, List<Mark> marks) {
        static Ballot create(List<Example> cases, ToIntFunction<Example> rating) {
            var byId = new HashMap<String, Integer>();
            cases.forEach(c -> byId.put(c.id(), rating.applyAsInt(c)));
            var tickets = shuffle(byId.keySet());
            // Decode by token, never by array position. Keep this deck fixed across all rounds.
            var marks =
                    tickets.reversed().stream()
                            .map(t -> new Mark(t.ticket(), byId.get(t.question())))
                            .toList();
            return new Ballot(List.copyOf(tickets), marks);
        }

        Map<String, Integer> votes() {
            return decode(tickets, marks);
        }
    }

    private record Arm(Policy policy, Ballot first, Ballot second, Ballot third) {
        Report grade() {
            return summarize(policy, first.votes(), second.votes(), third.votes());
        }
    }

    private static List<Arm> arms() {
        var first = Ballot.create(CASES, Example::left);
        var second = Ballot.create(CASES, Example::right);
        var arms = new ArrayList<Arm>();
        for (int gap : List.of(0, 1, 2)) {
            var candidates = CASES.stream().filter(c -> c.arbitrate(gap)).toList();
            var third = Ballot.create(candidates, Example::third);
            arms.add(new Arm(new Policy(4, gap).checked(), first, second, third));
        }
        return List.copyOf(arms);
    }

    @Test
    void closedReports() {
        var arms = arms();
        for (var arm : arms) verifyReport(arm, arm.grade());
        for (int i = 0; i < WARMUP + ROUNDS; i++) {
            String order = ORDERS.get(i % ORDERS.size());
            var raw = new long[3];
            for (char code : order.toCharArray()) {
                int index = code - 'A';
                var arm = arms.get(index);
                long start = System.nanoTime();
                for (int j = 0; j < REPORTS; j++) sink = arm.grade();
                raw[index] = System.nanoTime() - start;
                verifyReport(arm, sink);
            }
            if (i >= WARMUP) System.out.printf("E48 %s %d %d %d%n", order, raw[0], raw[1], raw[2]);
        }
    }

    private static void verifyReport(Arm arm, Report report) {
        int gap = arm.policy().maxGap();
        assertEquals(50, report.cases());
        assertEquals(DISPUTES[gap], report.disputed());
        assertEquals(50, report.results().size());
        assertEquals(.2, report.exactAgreement());
        assertEquals(.52, report.passAgreement());
        assertEquals(1.6, report.meanAbsoluteGap());
        assertEquals(PASS[gap], report.results().stream().filter(Result::pass).count());
        int crossed = 0;
        for (int i = 0; i < CASES.size(); i++) {
            var c = CASES.get(i);
            var result = report.results().get(i);
            assertEquals(c.id(), result.caseId());
            assertEquals(c.left(), result.left());
            assertEquals(c.right(), result.right());
            if (c.crosses()) {
                assertNotNull(result.arbiter());
                crossed++;
            }
            assertEquals(c.arbitrate(gap) ? Integer.valueOf(c.third()) : null, result.arbiter());
            double finalScore = c.arbitrate(gap) ? c.third() : (c.left() + c.right()) / 2d;
            assertEquals(finalScore, result.score());
            assertEquals(finalScore >= 4, result.pass());
        }
        assertEquals(24, crossed);
    }

    @Test
    void rejectMixedBallotsAndIncompleteAdjudication() {
        for (var arm : arms()) {
            var ids = new HashSet<UUID>();
            for (var b : List.of(arm.first(), arm.second(), arm.third())) {
                for (var ticket : b.tickets()) assertTrue(ids.add(ticket.ticket()));
                assertEquals(b.tickets().size(), b.votes().size());
                var repeated = new ArrayList<>(b.marks());
                repeated.set(0, b.marks().getLast());
                assertEquals(
                        400, assertThrows(Fault.class, () -> decode(b.tickets(), repeated)).status);
                var partial = b.marks().subList(1, b.marks().size());
                assertEquals(
                        400, assertThrows(Fault.class, () -> decode(b.tickets(), partial)).status);
                for (int badScore : List.of(0, 6)) {
                    var bad = new ArrayList<>(b.marks());
                    bad.set(0, new Mark(b.marks().getFirst().ticket(), badScore));
                    assertEquals(
                            400, assertThrows(Fault.class, () -> decode(b.tickets(), bad)).status);
                }
            }
            assertEquals(
                    400,
                    assertThrows(
                                    Fault.class,
                                    () -> decode(arm.first().tickets(), arm.second().marks()))
                            .status);
            var p = arm.policy();
            var left = arm.first().votes();
            var right = arm.second().votes();
            var decisions = arm.third().votes();
            assertEquals(
                    new TreeSet<>(decisions.keySet()), new TreeSet<>(disputed(p, left, right)));
            assertEquals(disputed(p, left, right), disputed(p, right, left));
            var missing = new HashMap<>(decisions);
            missing.remove(CASES.stream().filter(Example::crosses).findFirst().orElseThrow().id());
            var excessive = new HashMap<>(decisions);
            excessive.put(CASES.getFirst().id(), 5);
            for (var bad : List.of(missing, excessive))
                assertEquals(
                        409,
                        assertThrows(Fault.class, () -> summarize(p, left, right, bad)).status);
            right.remove(CASES.getFirst().id());
            assertEquals(409, assertThrows(Fault.class, () -> disputed(p, left, right)).status);
        }
    }
}
