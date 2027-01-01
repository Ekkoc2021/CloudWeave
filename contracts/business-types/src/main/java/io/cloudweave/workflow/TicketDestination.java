package io.cloudweave.workflow;

/** Studio only needs to know if the dispatch project has an approved destination. */
public interface TicketDestination {
    String endpoint(String project);
}
