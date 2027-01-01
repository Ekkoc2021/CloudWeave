package io.cloudweave.production;

import java.util.UUID;

public interface TrialMetrics {
    RolloutsPort.Stats stats(UUID trial, UUID release);
}
