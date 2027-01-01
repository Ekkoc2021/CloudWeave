package io.cloudweave.identity;

import io.cloudweave.transport.Subject;

import java.util.UUID;

/** Private signed messages. Live actors are always resolved from signed identifiers. */
final class IdentityMessages {
    private IdentityMessages() {}

    record Binding(Subject subject, UUID run, UUID release) {}
    record Duty(String project, String username) {}
    record Candidate(IdentityClient.Granted grant) {}
    record Preview(Subject owner, String member, long version) {}
    record Projection(PreviewMembers.Subject subject, IdentityClient.Granted grant) {}
    record Entry(UUID id, String project, String client, String actor, String action, String target) {}
}
