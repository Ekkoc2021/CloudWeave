package io.cloudweave.knowledge;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.production.LaunchPolicy.Evidence;

import org.junit.jupiter.api.Test;

class EvidenceLimitTest {
    private final Evidence limits = new Evidence(96, 32);

    @Test
    void exactThresholdPassesFullEvidence() {
        String text = "例".repeat(96);
        assertThat(EvidenceLayout.forPrompt(text, "例", limits)).isEqualTo(text);
    }

    @Test
    void selectARelevantWindowWithoutChangingStoredEvidence() {
        var raw = "头".repeat(100) + " alpha " + "尾".repeat(50);
        var part = EvidenceLayout.forPrompt(raw, "alpha", limits);
        assertThat(part).startsWith("【证据节选】").contains("alpha");
        assertThat(part.length()).isLessThanOrEqualTo(32 + "【证据节选】".length());
        assertThat(raw).endsWith("尾".repeat(50));
    }

    @Test
    void extractionDoesNotSplitSupplementaryCharacters() {
        String part = EvidenceLayout.forPrompt("🔥".repeat(88), "none", limits);
        assertThat(part.codePoints().noneMatch(c -> c >= 0xd800 && c <= 0xdfff)).isTrue();
    }
}
