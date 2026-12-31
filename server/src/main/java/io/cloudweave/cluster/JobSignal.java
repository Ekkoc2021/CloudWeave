package io.cloudweave.cluster;

import java.util.UUID;

/** A wake-up only. Consumers must compete for durable work under the normal priority and ACL rules. */
public record JobSignal(UUID id, Kind kind) {
    public enum Kind { INGEST, EVAL }
}
