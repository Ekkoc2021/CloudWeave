package io.cloudweave.runtime;

import io.cloudweave.identity.Actor;

import java.util.List;
import java.util.UUID;

/** The scoring contract never carries messages, raw events, arguments or document contents. */
public interface AssessmentEvidence {
    Summary capture(Actor actor, UUID job, int position, UUID run, boolean judge);

    record Summary(List<String> tools, List<String> skills, List<UUID> sources,
                   long latencyMs, long tokens, long costNano) {
        public Summary {
            tools = List.copyOf(tools);
            skills = List.copyOf(skills);
            sources = List.copyOf(sources);
            if (latencyMs < 0 || tokens < 0 || costNano < 0)
                throw new IllegalArgumentException("Invalid assessment counters");
        }
    }
}
