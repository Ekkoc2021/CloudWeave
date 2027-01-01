package io.cloudweave.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;

/** Tool rechecks the execution, inputs and approvals before sending anything externally. */
public interface ToolInvocation {
    String invoke(UUID run, String name, JsonNode args);
}
