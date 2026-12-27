package io.cloudweave.runtime;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

class RunSignalsTest {
    @Test
    void postCommitOnlyAndBounded() throws Exception {
        var signals = new RunSignals(null, true, 8);
        var id = UUID.randomUUID();
        try (var sub = signals.subscribe(id)) {
            signals.onTerminal(id);
            assertEquals(0, signals.status().pending());
            TransactionSynchronizationManager.initSynchronization();
            try {
                signals.onTerminal(id);
                sub.await(1);
                assertEquals(0, signals.status().awakenings());
                var callback = TransactionSynchronizationManager.getSynchronizations().getFirst();
                callback.afterCommit();
                sub.await(1);
                assertEquals(1, signals.status().awakenings());
                for (int i = 0; i < 512; i++) callback.afterCommit();
                assertEquals(512, signals.status().pending());
                assertEquals(1, signals.status().dropped());
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }
}
