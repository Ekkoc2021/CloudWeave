package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import java.util.Set;

public record Actor(
        String project,
        String client,
        String user,
        boolean admin,
        Set<String> agents,
        Set<String> knowledge) {
    public boolean canUse(String agent) {
        return admin || agents.contains(agent);
    }

    public boolean canRead(String kb) {
        return admin || knowledge.contains(kb);
    }

    public void manage() {
        if (!admin) throw Fault.forbidden();
    }
}
