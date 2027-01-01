package io.cloudweave.operations;

import io.cloudweave.identity.*;
import io.cloudweave.tool.ToolApprovals;
import io.cloudweave.workflow.Workflows;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
record LocalReviews(ToolApprovals tools, Workflows flows, DutyDirectory users)
        implements TaskNotices.Reviews {
    @Override
    public Set<String> pending(Actor actor) {
        Set<String> refs = new HashSet<>();
        if (actor.admin() || actor.role() == MemberProfile.Role.REVIEWER)
            tools.pendingIds(actor).forEach(id -> refs.add("TOOL:" + id));
        if (actor.admin())
            flows.reviews(actor).forEach(r -> refs.add("FLOW:" + r.execution().id()));
        return refs;
    }

    @Override
    public boolean eligible(String type, String project, String username, UUID task, boolean expired) {
        return users.lookup(project, username).map(subject -> switch (type) {
            case "TOOL" -> tools.eligibleForNotice(subject, task, expired);
            case "FLOW" -> flows.eligibleForNotice(subject, task);
            default -> false;
        }).orElse(false);
    }
}
