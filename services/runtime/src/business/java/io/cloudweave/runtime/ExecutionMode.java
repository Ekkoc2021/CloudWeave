package io.cloudweave.runtime;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.catalog.ReleaseCheck;

public interface ExecutionMode extends ReleaseCheck {
    AgentSpec.Mode mode();

    default void prepare(Execution execution) {}

    /** True requests one more model decision, within the common budget. */
    boolean generate(Execution execution);

    default void verify(Execution execution) {}
}
