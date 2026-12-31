package io.cloudweave.evaluation;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.identity.Actor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

record EvaluationContext(
        Actor actor,
        List<EvalRecords.Detail> jobs,
        Map<UUID, EvalRecords.Suite> suites,
        Map<UUID, AgentSpec> releases) {
    EvaluationContext(Actor actor, List<EvalRecords.Detail> jobs) {
        this(actor, jobs, Map.of(), Map.of());
    }

    EvaluationContext {
        jobs = List.copyOf(jobs);
        suites = Map.copyOf(suites);
        releases = Map.copyOf(releases);
    }
}
