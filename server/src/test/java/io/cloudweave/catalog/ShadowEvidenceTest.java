package io.cloudweave.catalog;

import io.cloudweave.assessment.AdmissionEvidence;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShadowEvidenceTest {
    private final Actor actor = new Actor("metro", "console", "owner", true, Set.of(), Set.of());
    private final UUID candidate = UUID.randomUUID();
    private final ReleasePolicyPort.Evidence proof = new ReleasePolicyPort.Evidence(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AdmissionEvidence admission = mock(AdmissionEvidence.class);
    private final ShadowEvidence shadow = new ShadowEvidence(db, admission);

    @Test
    void mismatchedShadowDoesNotAskEvaluationToAuthorize() {
        assertThrows(Fault.class, () -> shadow.check(actor, "mirror", candidate, proof));
        verifyNoInteractions(admission);
    }

    @Test
    void firstPublicationAndUpgradeUseTheActualStableVersion() {
        UUID online = UUID.randomUUID();
        when(db.queryForList(contains("tested.spec=proposed.spec"), eq(UUID.class), eq("mirror"),
                eq(actor.project()), eq(candidate), eq(proof.release())))
                .thenReturn(Collections.singletonList(null)).thenReturn(List.of(online));
        shadow.check(actor, "mirror", candidate, proof);
        shadow.check(actor, "mirror", candidate, proof);
        for (UUID stable : Arrays.asList(null, online)) {
            verify(admission).requirePass(actor, new AdmissionEvidence.Request(stable, proof.plan(),
                    proof.baseline(), proof.candidate(), proof.suite(), proof.release()));
        }
    }
}
