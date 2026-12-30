package io.cloudweave.identity;

import com.fasterxml.jackson.annotation.JsonIgnore;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.MemberProfile.*;

import java.time.Instant;
import java.util.*;

/**
 * Only trusted authentication code creates an Actor. Client identifies the grant epoch, not the
 * browser.
 */
public record Actor(
        String project,
        String client,
        String user,
        boolean admin,
        Set<String> agents,
        Set<String> knowledge,
        Role role,
        Channel channel,
        boolean delegable,
        int maxInFlight,
        Instant validUntil,
        @JsonIgnore Rights rights) {

    public Actor(
            String project,
            String client,
            String user,
            boolean admin,
            Set<String> agents,
            Set<String> knowledge) {
        this(
                project,
                client,
                user,
                admin,
                agents,
                knowledge,
                admin ? Role.OWNER : Role.VIEWER,
                Channel.BOOTSTRAP,
                false,
                Integer.MAX_VALUE,
                null,
                new Rights(agents, Set.of(), Set.of()));
    }

    public boolean canUse(String agent) {
        return role != Role.REVIEWER && (admin || agents.contains(agent));
    }

    public boolean canRead(String kb) {
        return role != Role.REVIEWER && (admin || knowledge.contains(kb));
    }

    public boolean fullLibrary() {
        return admin || channel == Channel.BOOTSTRAP;
    }

    public boolean canReadDocument(String kb, String doc) {
        return canRead(kb) && (fullLibrary() || rights.documents().contains(kb + "/" + doc));
    }

    public void requireToolReviewer() {
        if (!admin && !(role == Role.REVIEWER && channel == Channel.CONSOLE))
            throw Fault.forbidden();
    }

    public boolean canReview(String agent, String tool, String object) {
        if (role == Role.REVIEWER)
            return channel == Channel.CONSOLE
                    && rights.agents().contains(agent)
                    && Rights.validValue(object)
                    && rights.objects().contains(tool + "/" + object);
        return admin && canCall(tool, object);
    }

    public boolean canCall(String tool, String value) {
        if (role == Role.REVIEWER) return false;
        if (role == Role.OWNER) return true;
        if (tool.equals("current_date"))
            return channel == Channel.BOOTSTRAP || rights.objects().contains(tool);
        return Rights.validValue(value) && rights.objects().contains(tool + "/" + value);
    }

    public void manage() {
        if (!admin) throw Fault.forbidden();
    }

    public void own() {
        if (role != Role.OWNER) throw Fault.forbidden();
    }

    public void edit(String key) {
        if (!admin && !(role == Role.DEVELOPER && canUse(key))) throw Fault.forbidden();
    }
}
