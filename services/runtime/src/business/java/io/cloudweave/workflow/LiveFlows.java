package io.cloudweave.workflow;

import org.springframework.jdbc.core.JdbcTemplate;

@org.springframework.stereotype.Component
public record LiveFlows(FlowGraph graph, JdbcTemplate db) implements FlowChecks {
    public void validate(FlowDefinition definition) {
        definition.check();
        graph.validate(definition);
    }

    public boolean scheduled(String project, String target, long version) {
        return db.queryForObject(
                                        "select exists(select from cw_flow_schedule where project=?"
                                                + " and job_key=? and version=? and enabled)",
                                        Boolean.class,
                                        project,
                                        target,
                                        version);
    }
}
