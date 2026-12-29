package io.cloudweave.governance;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class RunProbeTest {
    @Test
    void peakPhaseAndComponentsBelongToOneCall() {
        try (var probe = RunProbe.begin()) {
            RunProbe.measure(true, 800_000, 600, 700, 80_000);
            RunProbe.measure(false, 950_000, 100, 320, -1);
            RunProbe.measure(true, 700_000, 300, 400, 20_000);
            assertThat(RunProbe.snapshot())
                    .containsEntry("maxBillingUs", 950L)
                    .containsEntry("peakIsReserve", 0L)
                    .containsEntry("peakLockUs", 100L)
                    .containsEntry("peakServerUs", 320L)
                    .containsEntry("reservePeakLockUs", 600L)
                    .containsEntry("settleCommitUs", 0L)
                    .doesNotContainKey("peakFinishUs");
        }
        assertThat(RunProbe.snapshot()).isEmpty();
    }

    @Test
    void explicitFinishCanBeZeroAndTiesKeepTheFirstOperation() {
        try (var probe = RunProbe.begin()) {
            RunProbe.measure(true, 920_000, 23, 90, 300);
            RunProbe.measure(false, 920_000, 8, 62, 400_000);
            assertThat(RunProbe.snapshot())
                    .containsEntry("peakIsReserve", 1L)
                    .containsEntry("peakLockUs", 23L)
                    .containsEntry("peakFinishUs", 0L);
        }
    }

    @Test
    void compatiblePeakHasNoForeignBreakdown() {
        try (var probe = RunProbe.begin()) {
            RunProbe.measure(true, 520_000, 100, 190, 200_000);
            RunProbe.billing(650_000);
            assertThat(RunProbe.snapshot())
                    .containsEntry("maxBillingUs", 650L)
                    .doesNotContainKeys(
                            "peakIsReserve", "peakLockUs", "peakFinishUs", "peakServerUs");
        }
    }
}
