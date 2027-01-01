package io.cloudweave.runtime;

import io.cloudweave.identity.Actor;
import java.util.Set;
import java.util.UUID;

/** Read-only, tenant-scoped checks used by the tool approval lifecycle. */
public interface ToolRunsPort {
    boolean submitted(Actor actor, String key, String idem);
    Set<UUID> active(String project, Set<UUID> ids);
}
