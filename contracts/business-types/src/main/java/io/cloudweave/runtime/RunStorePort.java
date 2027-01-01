package io.cloudweave.runtime;

import io.cloudweave.identity.Actor;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Public business actions only. Runtime owns worker leases, transaction state and persistence. */
public interface RunStorePort {
    Run require(Actor actor, UUID id);

    Run evaluate(Actor actor, String key, UUID release, UUID job,
                 int position, Run.Input input, boolean judge);

    Run assess(Actor actor, String key, UUID release, UUID test, String questions);

    Run cancel(Actor actor, UUID id);

    /** The tool owner may verify arguments, never inspect the prompt, answer or history. */
    record ToolTask(String project, String client, String user, Instant authUntil,
                    String agentKey, UUID releaseId, Map<String, String> inputs) {
        public ToolTask {
            inputs = inputs == null ? null : Map.copyOf(inputs);
        }
    }

    ToolTask executing(UUID id);
}
