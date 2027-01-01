package io.cloudweave.production;

import java.util.*;
import io.cloudweave.identity.Actor;

public interface GuardPort {
    record Version(long revision, GuardPolicy config, boolean boxRegistered) {}

    record ToolLimits(long revision, Set<String> disabled, int approvalSeconds, int retentionMinutes) {
        public ToolLimits {
            disabled = Set.copyOf(disabled);
        }
    }

    ToolLimits tools(String project);
    void preview(Actor owner, long revision, String text, Map<String, String> fields);
    void check(Actor a, String text, Map<String, String> fields);
}
