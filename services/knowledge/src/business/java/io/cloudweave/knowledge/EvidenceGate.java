package io.cloudweave.knowledge;

import java.util.*;
import java.util.regex.Pattern;

/** Compile once per question. Only the authorized body, never its title, can supply evidence. */
final class EvidenceGate {
    enum Reason {
        ACCEPT,
        UNKNOWN_ENTITY,
        AMBIGUOUS_ENTITY,
        ENTITY_MISMATCH,
        UNKNOWN_TOPIC,
        MISSING_TOPIC,
        IDENTIFIER,
        COVERAGE
    }

    record Result(List<Ranking.Hit> hits, Map<Reason, Integer> rejected) {}

    private static final Pattern CODE = Pattern.compile("[a-z0-9]+(?:[-_.][a-z0-9]+)*");
    private final EvidencePolicy policy;
    private final Set<String> identifiers;
    private final List<List<String>> active;
    private final List<String> terms;
    private final List<EntityMatcher.Binding> bindings;

    EvidenceGate(EvidencePolicy policy, String question) {
        this.policy = policy;
        String query = policy == null ? "" : EvidencePolicy.normalize(question);
        bindings =
                policy == null
                        ? List.of()
                        : policy.entities().stream()
                                .map(d -> new EntityMatcher(d).bind(query))
                                .flatMap(Optional::stream)
                                .toList();
        identifiers = policy != null && policy.exactIdentifiers() ? codes(query) : Set.of();
        active =
                policy == null
                        ? List.of()
                        : policy.topics().stream()
                                .filter(g -> g.stream().anyMatch(t -> contains(query, t)))
                                .toList();
        terms = policy != null && policy.minCoverage() > 0 ? TextIndex.keywords(query) : List.of();
    }

    // Latin words use token boundaries. Chinese phrases can occur within a sentence.
    static boolean contains(String body, String term) {
        for (int at = body.indexOf(term); at >= 0; at = body.indexOf(term, at + 1)) {
            int end = at + term.length();
            if (at > 0 && latin(term.charAt(0)) && latin(body.charAt(at - 1))) continue;
            if (end < body.length()
                    && latin(term.charAt(term.length() - 1))
                    && latin(body.charAt(end))) continue;
            return true;
        }
        return false;
    }

    private static boolean latin(char c) {
        return c >= 'a' && c <= 'z' || c >= '0' && c <= '9';
    }

    private static Set<String> codes(String text) {
        var result = new HashSet<String>();
        var matcher = CODE.matcher(text);
        while (matcher.find()) {
            String value = matcher.group();
            if (value.chars().anyMatch(Character::isDigit)
                    && (value.length() >= 3 || value.chars().anyMatch(Character::isLetter)))
                result.add(value);
        }
        return result;
    }

    Reason check(String excerpt) {
        if (policy == null) return Reason.ACCEPT;
        if (policy.requireTopic() && active.isEmpty()) return Reason.UNKNOWN_TOPIC;
        String body = EvidencePolicy.normalize(excerpt);
        for (var binding : bindings) {
            var reason = binding.check(body);
            if (reason != Reason.ACCEPT) return reason;
        }
        if (!identifiers.isEmpty() && !codes(body).containsAll(identifiers))
            return Reason.IDENTIFIER;
        for (var group : active)
            if (group.stream().noneMatch(t -> contains(body, t))) return Reason.MISSING_TOPIC;
        if (policy.minCoverage() > 0) {
            Set<String> document = new HashSet<>(TextIndex.keywords(body));
            if (terms.isEmpty()
                    || terms.stream().filter(document::contains).count() / (double) terms.size()
                            < policy.minCoverage()) return Reason.COVERAGE;
        }
        return Reason.ACCEPT;
    }

    Result filter(List<Ranking.Hit> input) {
        if (policy == null) return new Result(input, Map.of());
        var allowed = new ArrayList<Ranking.Hit>();
        var rejected = new EnumMap<Reason, Integer>(Reason.class);
        for (var hit : input) {
            Reason reason = check(hit.source().excerpt());
            if (reason == Reason.ACCEPT) allowed.add(hit);
            else rejected.merge(reason, 1, Integer::sum);
        }
        return new Result(List.copyOf(allowed), Map.copyOf(rejected));
    }
}
