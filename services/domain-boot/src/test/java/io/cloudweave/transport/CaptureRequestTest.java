package io.cloudweave.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.runtime.AssessmentEvidence;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CaptureRequestTest {
    private final Actor actor = new Actor("p", "client", "user", true, Set.of(), Set.of());
    private final Identities identities = mock(Identities.class);
    private final AssessmentEvidence provider = mock(AssessmentEvidence.class);
    private final UUID job = UUID.randomUUID();
    private final UUID run = UUID.randomUUID();

    @Test
    void captureReauthenticatesExactlyTheSignedSubjectAndReturnsOnlyTheProjection() throws Exception {
        var env = new MockEnvironment().withProperty("cw.domain", "evaluation");
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var encode = Base64.getEncoder();
        env.setProperty("cw.rpc.private", encode.encodeToString(keys.getPrivate().getEncoded()));
        env.setProperty("cw.rpc.peers", "evaluation=" + encode.encodeToString(keys.getPublic().getEncoded()));
        var mapper = new ObjectMapper();
        var channel = new Channel(env, mapper);
        var query = new CaptureRequest(Subject.of(actor), job, 2, run, false);
        var call = channel.request(CaptureRequest.ACTION, query);
        var denied = channel.serve(call, CaptureRequest.ACTION, Set.of("iam"), CaptureRequest.class,
                request -> request.resolve(identities, provider));
        assertThat(denied.getStatus()).isEqualTo(403);
        verifyNoInteractions(identities, provider);
        when(identities.resolve("p", "client", "user", null)).thenReturn(actor);
        var evidence = new AssessmentEvidence.Summary(List.of("lookup"), List.of(), List.of(), 8, 20, 90);
        when(provider.capture(actor, job, 2, run, false)).thenReturn(evidence);
        var result = channel.serve(call, CaptureRequest.ACTION, Set.of("evaluation"), CaptureRequest.class,
                request -> request.resolve(identities, provider));
        assertThat(channel.read(result, AssessmentEvidence.Summary.class)).isEqualTo(evidence);
        var fields = mapper.readTree(result.getBody().toByteArray()).properties();
        assertThat(fields).extracting(java.util.Map.Entry::getKey)
                .containsExactlyInAnyOrder("tools", "skills", "sources", "latencyMs", "tokens", "costNano");
        verify(identities).resolve("p", "client", "user", null);
        verify(provider).capture(actor, job, 2, run, false);
    }

    @Test
    void invalidAssignmentAndRevokedSubjectNeverReachRuntimeProjection() {
        for (var invalid : List.of(new CaptureRequest(null, job, 1, run, false),
                new CaptureRequest(Subject.of(actor), null, 1, run, false),
                new CaptureRequest(Subject.of(actor), job, -1, run, false),
                new CaptureRequest(Subject.of(actor), job, 1, null, false))) {
            assertThatThrownBy(() -> invalid.resolve(identities, provider)).isInstanceOf(Fault.class);
        }
        verifyNoInteractions(identities);
        when(identities.resolve("p", "client", "user", null)).thenThrow(Fault.forbidden());
        var query = new CaptureRequest(Subject.of(actor), job, 0, run, true);
        assertThatThrownBy(() -> query.resolve(identities, provider)).isInstanceOf(Fault.class);
        verifyNoInteractions(provider);
    }
}
