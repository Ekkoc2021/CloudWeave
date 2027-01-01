package io.cloudweave.assessment;

import io.cloudweave.identity.Actor;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Signed assessment work may request pricing evidence, never raw ledger entries. */
public interface UsageEvidence {
    int MAX_BATCH = 256;

    record Charge(UUID run, String model, long revision, long inputRate, long outputRate,
                  long cost, boolean reported, boolean chat, boolean clean) {}

    List<Charge> read(Actor actor, Set<UUID> runs);
}
