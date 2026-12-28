package io.cloudweave.skill;

import static io.cloudweave.catalog.DiscoveryPlan.Match.*;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class SemanticRouterTest {
    final float[] query = {1, 0};
    final List<SemanticRouter.Candidate> labels =
            List.of(
                    new SemanticRouter.Candidate("late", "A", false),
                    new SemanticRouter.Candidate("early", "B", false),
                    new SemanticRouter.Candidate("exact", "C", true));

    @Test
    void hybridPinsLiteralAndBoundsOthers() {
        assertThat(SemanticRouter.rank(HYBRID, 2, .7, query, labels, key -> query))
                .containsExactly("exact", "early");
    }

    @Test
    void vectorRejectsOrthogonalAndOpposite() {
        assertThat(SemanticRouter.rank(VECTOR, 3, .7, query, labels, key -> new float[] {0, 1}))
                .isEmpty();
        assertThat(SemanticRouter.cosine(query, new float[] {-3, 0})).isEqualTo(-1);
    }

    @Test
    void rejectsMalformedEmbeddings() {
        for (float[] bad : List.of(new float[] {1}, new float[] {0, 0}, new float[] {Float.NaN, 0}))
            assertThatThrownBy(() -> SemanticRouter.cosine(query, bad)).isInstanceOf(Fault.class);
    }
}
