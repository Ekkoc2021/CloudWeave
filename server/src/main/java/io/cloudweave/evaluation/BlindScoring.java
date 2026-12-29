package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;

import java.security.SecureRandom;
import java.util.*;

/** Pure adjudication policy. Cross-cutoff disagreements always require a third reader. */
final class BlindScoring {
    private static final SecureRandom RANDOM = new SecureRandom();

    record Policy(int passAt, int maxGap) {
        Policy checked() {
            if (passAt < 2 || passAt > 5 || maxGap < 0 || maxGap > 3)
                throw Fault.invalid("通过分应为 2–5，可容忍分差应为 0–3");
            return this;
        }

        boolean dispute(int left, int right) {
            return (left >= passAt) != (right >= passAt) || Math.abs(left - right) > maxGap;
        }
    }

    record Ticket(UUID ticket, String question) {}

    record Mark(UUID ticket, int score) {}

    record Result(
            String caseId, int left, int right, Integer arbiter, double score, boolean pass) {}

    record Report(
            int cases,
            int disputed,
            double exactAgreement,
            double passAgreement,
            double meanAbsoluteGap,
            List<Result> results) {}

    static List<Ticket> shuffle(Collection<String> questions) {
        var deck = new ArrayList<Ticket>();
        for (String id : questions) deck.add(new Ticket(UUID.randomUUID(), id));
        Collections.shuffle(deck, RANDOM);
        return deck;
    }

    static Map<String, Integer> decode(List<Ticket> tickets, List<Mark> marks) {
        if (marks == null || marks.size() != tickets.size() || marks.isEmpty())
            throw Fault.invalid("请一次提交所有题目");
        var mapping = new HashMap<UUID, String>();
        tickets.forEach(t -> mapping.put(t.ticket, t.question));
        Map<String, Integer> scores = new LinkedHashMap<>();
        for (var m : marks) {
            if (m == null || m.score < 1 || m.score > 5 || !mapping.containsKey(m.ticket))
                throw Fault.invalid("票号不匹配或评分越界");
            scores.put(mapping.remove(m.ticket), m.score);
        }
        return scores;
    }

    static List<String> disputed(Policy p, Map<String, Integer> a, Map<String, Integer> b) {
        if (a.isEmpty() || !a.keySet().equals(b.keySet())) throw Fault.conflict("两份评分覆盖不同");
        return a.keySet().stream().filter(id -> p.dispute(a.get(id), b.get(id))).sorted().toList();
    }

    static Report summarize(
            Policy p, Map<String, Integer> a, Map<String, Integer> b, Map<String, Integer> c) {
        var disputed = disputed(p, a, b);
        if (!c.keySet().equals(Set.copyOf(disputed))) throw Fault.conflict("仲裁缺失或超出范围");
        int exact = 0, same = 0, gap = 0;
        var results = new ArrayList<Result>();
        for (var id : new TreeSet<>(a.keySet())) {
            int l = a.get(id), r = b.get(id);
            if (l == r) exact++;
            if ((l >= p.passAt) == (r >= p.passAt)) same++;
            gap += Math.abs(l - r);
            double score = c.containsKey(id) ? c.get(id) : (l + r) / 2.0;
            results.add(new Result(id, l, r, c.get(id), score, score >= p.passAt));
        }
        double n = a.size();
        return new Report(a.size(), c.size(), exact / n, same / n, gap / n, results);
    }

    private BlindScoring() {}
}
