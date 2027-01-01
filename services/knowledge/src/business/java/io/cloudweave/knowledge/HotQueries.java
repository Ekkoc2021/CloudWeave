package io.cloudweave.knowledge;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/**
 * Two hits to admit. Entries never leave the process and are keyed by access scope and corpus
 * revisions.
 */
@Component
final class HotQueries {
    record Key(
            String project,
            String client,
            String user,
            List<Knowledge.Index> indexes,
            String profile,
            int limit,
            String query) {}

    private record Slot(Instant expires, List<Knowledge.Source> sources) {}

    private final Map<Key, Slot> slots = new LinkedHashMap<>(32, .75f, true);

    synchronized Optional<List<Knowledge.Source>> get(Key key) {
        var now = Instant.now();
        slots.values().removeIf(slot -> !slot.expires().isAfter(now));
        return Optional.ofNullable(slots.get(key)).map(Slot::sources);
    }

    synchronized void record(Key key, int ttl, List<Knowledge.Source> sources) {
        if (ttl == 0 || sources.isEmpty()) return;
        slots.put(
                key,
                new Slot(
                        Instant.now().plusSeconds(ttl),
                        slots.containsKey(key) && slots.get(key).expires().isAfter(Instant.now())
                                ? List.copyOf(sources)
                                : null));
        while (slots.size() > 256) slots.remove(slots.keySet().iterator().next());
    }

    synchronized void evict(String project, String kb) {
        slots.keySet()
                .removeIf(
                        key ->
                                key.project().equals(project)
                                        && key.indexes().stream().anyMatch(i -> i.kb().equals(kb)));
    }
}
