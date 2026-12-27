package io.cloudweave.knowledge;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;
import io.cloudweave.runtime.Run;

import org.junit.jupiter.api.Test;

import java.util.*;

class KnowledgeTest {
    private final Run.Citation first = new Run.Citation("a", "title", "p1", "v1");
    private final Run.Citation second = new Run.Citation("b", "title", "p2", "v1");

    @Test
    void keepsOrderedSubsetOfTheEvidence() {
        assertThat(RagMode.select("条款[2]另见[1][2]", List.of(first, second)))
                .containsExactly(second, first);
    }

    @Test
    void inventedReferenceIsRejected() {
        assertThatThrownBy(() -> RagMode.select("来源[2]", List.of(first))).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> RagMode.select("不带来源", List.of(first))).isInstanceOf(Fault.class);
    }

    @Test
    void chunksHandleUnicodeAndLimits() {
        String sample = "宽带📡".repeat(450);
        assertThat(String.join("", TextIndex.split(sample))).isEqualTo(sample);
        assertThatThrownBy(() -> TextIndex.split("a".repeat(16001))).isInstanceOf(Fault.class);
        assertThat(TextIndex.keywords("工单升级 CWE-20")).contains("工单", "升级", "cwe", "20");
    }
}
