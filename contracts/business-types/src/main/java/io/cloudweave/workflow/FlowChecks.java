package io.cloudweave.workflow;

public interface FlowChecks {
    void validate(FlowDefinition definition);
    boolean scheduled(String project, String target, long version);
}
