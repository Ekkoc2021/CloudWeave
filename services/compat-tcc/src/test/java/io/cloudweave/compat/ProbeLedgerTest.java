package io.cloudweave.compat;

import org.junit.jupiter.api.Test;

import static io.cloudweave.compat.ProbeLedger.State.*;
import static org.assertj.core.api.Assertions.assertThat;

class ProbeLedgerTest {
    private final ProbeLedger ledger = new ProbeLedger();

    @Test
    void repeatedPrepareAndCommitDoNotDoubleCharge() {
        assertThat(ledger.tryHold("run:budget", "x1", 20)).isTrue();
        assertThat(ledger.tryHold("run:budget", "x1", 20)).isTrue();
        assertThat(ledger.tryHold("run:budget", "x1", 30)).isFalse();
        assertThat(ledger.decide("run:budget", "x1", CONFIRMED)).isTrue();
        assertThat(ledger.decide("run:budget", "x1", CONFIRMED)).isTrue();
        assertThat(ledger.decide("run:budget", "x1", CANCELLED)).isFalse();
        assertThat(ledger.find("run:budget")).isEqualTo(new ProbeLedger.Entry("x1", 20, CONFIRMED));
    }

    @Test
    void emptyRollbackBlocksLateTryAndRepeatedCancelIsHarmless() {
        assertThat(ledger.decide("run:slot", "x2", CANCELLED)).isTrue();
        assertThat(ledger.decide("run:slot", "x2", CANCELLED)).isTrue();
        assertThat(ledger.tryHold("run:slot", "x2", 1)).isFalse();
        assertThat(ledger.decide("run:slot", "x2", CONFIRMED)).isFalse();
        assertThat(ledger.find("run:slot")).isEqualTo(new ProbeLedger.Entry("x2", 0, CANCELLED));
    }

    @Test
    void replayInAnotherTransactionCannotReleaseTheOriginalHold() {
        assertThat(ledger.tryHold("run:slot", "x1", 1)).isTrue();
        assertThat(ledger.tryHold("run:slot", "x2", 1)).isFalse();
        assertThat(ledger.decide("run:slot", "x2", CANCELLED)).isTrue();
        assertThat(ledger.find("run:slot")).isEqualTo(new ProbeLedger.Entry("x1", 1, HELD));
    }
}
