package io.cloudweave.tool;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.identity.Actor;
import io.cloudweave.production.GuardPolicy;
import io.cloudweave.runtime.Run;
import java.util.List;

/** Preview output has labels, rule codes and counts only. Never echo business object values. */
public interface ToolInspectionPort {
    interface Report {
        enum Status { PASS, BLOCK, HIDDEN, APPROVAL, NOTICE }
        record Check(String category, String resource, Status status, String code, String detail) {}
    }
    record Review(long revision, int count, boolean ownerRequired, int seconds, List<Report.Check> checks) {}

    Review evaluate(Actor actor, String key, AgentSpec spec, Run.Input input, GuardPolicy policy);
    void validateChild(Actor actor, String key, AgentSpec child, Run.Input projected);
}
