package io.cloudweave.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.identity.*;
import io.cloudweave.model.*;
import io.cloudweave.production.LaunchPolicy;
import io.cloudweave.transport.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.security.KeyPairGenerator;
import java.util.*;

class AssessmentRetrievalTest {
    @Test
    void onlyInternalAssessmentSearchMarksTheEmbeddingClient() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var env = new MockEnvironment().withProperty("cw.domain", "runtime")
                .withProperty("cw.rpc.private", Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()))
                .withProperty("cw.rpc.peers", "runtime=" + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
        var json = new ObjectMapper().findAndRegisterModules();
        var channel = new Channel(env, json);
        var actor = new Actor("telco", "grant", "user", false, Set.of(), Set.of("line"));
        var identities = mock(Identities.class);
        when(identities.resolve("telco", "grant", "user", null)).thenReturn(actor);
        var normal = mock(ModelPort.class);
        var assessment = mock(ModelPort.class);
        when(normal.forAssessment()).thenReturn(assessment);
        var profile = new ModelProfile("test", ModelProfile.Kind.EMBEDDING, "local", "e",
                null, null, false, false);
        var original = new ModelDirectoryPort.Target(profile, normal);
        var knowledge = mock(Knowledge.class);
        when(knowledge.indexes(actor, List.of("line")))
                .thenReturn(List.of(new Knowledge.Index("line", "e", "embed@1", 1)));
        when(knowledge.model(eq(actor), any())).thenReturn(original);
        var plans = mock(RetrievalPlans.class);
        when(plans.resolve(actor, null, "line", 1)).thenReturn(RetrievalProfile.legacy(.5));
        var meter = mock(RetrievalMeter.class);
        when(meter.embed(any(), any(), any(), any(), any())).thenReturn(new float[]{1, 0});
        var engine = new RetrievalEngine(knowledge, mock(LibraryBudget.class), plans,
                mock(CandidateStore.class), mock(Reranker.class), new HotQueries(new SimpleMeterRegistry(), 0),
                identities, meter, mock(DocumentHeat.class));
        var rpc = new LibraryEndpoint().knowledgeRpc(mock(ApplicationContext.class), channel, knowledge,
                engine, identities, mock(GrantDocuments.class)).getRef();
        var subject = Subject.of(actor);
        var run = UUID.randomUUID();
        var limits = LaunchPolicy.defaults().evidence();
        var scheduled = new Messages.Search(subject, "line", null, "assessment=false", 1, false, run, limits, true);
        var legacy = new Messages.Search(subject, "line", null, "assessment=true", 1, false, run, limits);
        var oldPayload = json.valueToTree(legacy);
        ((com.fasterxml.jackson.databind.node.ObjectNode) oldPayload).remove("assessment");
        for (var body : List.of(scheduled, oldPayload)) {
            var result = channel.read(rpc.search(channel.request("knowledge.search", body)), SearchResult.class);
            assertTrue(result.page().isEmpty());
        }
        // Direct HTTP search has no lane argument, even if its query looks like a control field.
        engine.search(actor, "line", null, "assessment=true", 1, false, notice -> {}, null);
        verify(meter).embed(actor, run, "SEARCH", new ModelDirectoryPort.Target(profile, assessment), "assessment=false");
        verify(meter).embed(actor, run, "SEARCH", original, "assessment=true");
        verify(meter).embed(actor, null, "SEARCH", original, "assessment=true");
        verify(normal).forAssessment();
    }
}
