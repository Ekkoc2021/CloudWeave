package io.cloudweave.operations;

import java.util.List;

/**
 * Approval index changes. The producer returns only inbox metadata.
 * One item is a complete state or a null tombstone. Advance the per-key
 * cursor and apply it in one IAM transaction, then acknowledge the IDs.
 */
public interface WorkFeed {
    enum Source { RUNTIME, TOOL }

    record Update(long id, String project, String ref, String item) {}

    record Batch(List<Update> entries) {
        public Batch {
            entries = List.copyOf(entries);
        }
    }

    Batch pull(Source source, int limit);

    void ack(Source source, List<Long> ids);
}
