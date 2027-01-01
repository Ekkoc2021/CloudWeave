package io.cloudweave.identity;

import io.cloudweave.common.Fault;
import java.util.*;

/** Look up the minimal release identity needed to grant access or invalidate stale tasks. */
public interface GrantCatalog {
    record Request(String project, Set<String> keys) {
        public Request {
            keys = Set.copyOf(keys);
            if (project == null || project.isBlank() || keys.size() > 501)
                throw Fault.invalid("Invalid grant query");
        }
    }

    record Published(UUID release, long deployment) {}
    record Batch(Map<String, Published> values) {
        public Batch {
            values = Map.copyOf(values);
        }

        public Optional<UUID> active(String key) {
            return Optional.ofNullable(values.get(key)).map(Published::release);
        }
    }

    Batch published(Request request);
}
