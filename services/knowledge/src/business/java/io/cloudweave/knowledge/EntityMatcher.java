package io.cloudweave.knowledge;

import java.util.Optional;

record EntityMatcher(EntityDimension policy) {
    private static final int UNKNOWN = -1, AMBIGUOUS = -2;

    // Matching is conservative. A paragraph mentioning two stores cannot bind a time to one.
    private int resolve(String text) {
        int found = UNKNOWN;
        for (int i = 0; i < policy.values().size(); i++) {
            for (String alias : policy.values().get(i)) {
                if (!EvidenceGate.contains(text, alias)) continue;
                if (found != UNKNOWN) return AMBIGUOUS;
                found = i;
                break;
            }
        }
        return found;
    }

    Optional<Binding> bind(String normalizedQuery) {
        int id = resolve(normalizedQuery);
        if (id == UNKNOWN
                && !policy.required()
                && policy.triggers().stream().noneMatch(t -> EvidenceGate.contains(normalizedQuery, t)))
            return Optional.empty();
        return Optional.of(new Binding(this, id));
    }

    record Binding(EntityMatcher dimension, int expected) {
        EvidenceGate.Reason check(String body) {
            if (expected == UNKNOWN) return EvidenceGate.Reason.UNKNOWN_ENTITY;
            if (expected == AMBIGUOUS) return EvidenceGate.Reason.AMBIGUOUS_ENTITY;
            int actual = dimension.resolve(body);
            if (actual == AMBIGUOUS) return EvidenceGate.Reason.AMBIGUOUS_ENTITY;
            return actual == expected
                    ? EvidenceGate.Reason.ACCEPT
                    : EvidenceGate.Reason.ENTITY_MISMATCH;
        }
    }
}
