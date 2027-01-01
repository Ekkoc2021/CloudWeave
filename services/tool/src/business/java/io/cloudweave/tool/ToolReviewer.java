package io.cloudweave.tool;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile.Channel;
import io.cloudweave.identity.MemberProfile.Role;
import io.cloudweave.identity.Rights;

/** Reviewers may vote only through a console and within the assigned agent and object range. */
public final class ToolReviewer {
    private ToolReviewer() {}

    public static void require(Actor actor) {
        if (!actor.admin() && !(actor.role() == Role.REVIEWER && actor.channel() == Channel.CONSOLE))
            throw Fault.forbidden();
    }

    public static boolean canReview(Actor actor, String agent, String tool, String object) {
        if (actor.role() != Role.REVIEWER) return actor.admin() && actor.canCall(tool, object);
        return actor.channel() == Channel.CONSOLE
                && actor.rights().agents().contains(agent)
                && Rights.validValue(object)
                && actor.rights().objects().contains(tool + "/" + object);
    }
}
