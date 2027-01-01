package io.cloudweave.tool;

import io.cloudweave.catalog.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.runtime.Run;
import io.cloudweave.tool.ApprovalPolicy.*;
import java.util.*;

public interface ToolApprovalsPort {
    @FunctionalInterface
    interface Binding {
        Binding AUTOMATIC = run -> {};

        void bind(UUID run);
    }

    Settings configure(Actor actor, String key, Change change);
    void requireUnattended(Actor actor, String key, AgentSpec spec, List<Map<String, String>> samples);
    Binding authorize(Actor actor, String key, CatalogPort.Published release, Run.Input input, String idem);
}
