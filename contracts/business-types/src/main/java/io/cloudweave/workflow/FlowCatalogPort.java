package io.cloudweave.workflow;

import java.util.*;
import java.time.*;
import io.cloudweave.identity.Actor;

public interface FlowCatalogPort {
    record Plan(
            FlowDefinition graph, Map<String, UUID> releases, Map<String, List<String>> fields) {}

    void checkReviewObjects(Actor actor, Plan plan, Map<String, String> input, List<String> visited);
    Plan resolve(Actor actor, String ref);
}
