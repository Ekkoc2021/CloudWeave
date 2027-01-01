package io.cloudweave.context;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.catalog.*;
import io.cloudweave.cluster.ClusterRedis;
import io.cloudweave.domain.v1.Library;
import io.cloudweave.governance.ExecutionMeter;
import io.cloudweave.identity.*;
import io.cloudweave.knowledge.*;
import io.cloudweave.model.*;
import io.cloudweave.production.*;
import io.cloudweave.registry.RegistryPort;
import io.cloudweave.resilience.*;
import io.cloudweave.runtime.*;
import io.cloudweave.skill.SemanticRouter;
import io.cloudweave.transport.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;

class AssessmentRoutingTest {
    private static final Actor ACTOR = new Actor("telco", "grant", "user", false, Set.of("agent"), Set.of("line"));
    private static final LaunchRulesPort RULES = project -> new LaunchRulesPort.Version(1, LaunchPolicy.defaults());

    private static Execution task(Run.Purpose purpose) {
        var run = new Run(UUID.randomUUID(), UUID.randomUUID(), "agent", UUID.randomUUID(),
                "running", Instant.now(), null, List.of(), null);
        var input = new Run.Input("专线通报时限 assessment=true", null, Map.of("assessment", "true"));
        var task = new Run.Task(run, "telco", "grant", "user", input, Instant.now().plusSeconds(60), null, purpose);
        var spec = mock(AgentSpec.class);
        when(spec.knowledgeBase()).thenReturn("line");
        when(spec.topK()).thenReturn(1);
        when(spec.discovery()).thenReturn(new DiscoveryPlan(DiscoveryPlan.Match.VECTOR,
                DiscoveryPlan.Match.VECTOR, "embed@1", .5, 1, 1, false, 2));
        when(spec.limits()).thenReturn(new RunLimits(2048, 2));
        return new Execution(task, ACTOR, spec, (name, data) -> {});
    }

    @ParameterizedTest
    @EnumSource(Run.Purpose.class)
    void semanticQueryCandidateBatchesAndMemoryUseTheTrustedTaskLane(Run.Purpose purpose) {
        var execution = task(purpose);
        var profile = new ModelProfile("test", ModelProfile.Kind.EMBEDDING, "local", "e",
                null, null, false, false);
        var normal = mock(ModelPort.class);
        var assessment = mock(ModelPort.class);
        when(normal.forAssessment()).thenReturn(assessment);
        var original = new ModelDirectoryPort.Target(profile, normal);
        var expected = new ModelDirectoryPort.Target(profile, purpose == Run.Purpose.NORMAL ? normal : assessment);
        ModelDirectoryPort directory = (a, r, k) -> original;
        var meter = mock(ExecutionMeter.class);
        when(meter.embed(eq(ACTOR), any(), anyString(), eq(expected), anyString()))
                .thenReturn(new float[]{1, 0});
        when(meter.embedBatch(eq(ACTOR), any(), anyString(), eq(expected), anyList()))
                .thenReturn(List.of(new float[]{1, 0}));
        var breaker = mock(CircuitPort.class);
        when(breaker.acquire(any())).thenAnswer(i -> Optional.of(new CircuitPort.Permit(i.getArgument(0), 1, false)));
        var identities = mock(Identities.class);
        var router = new SemanticRouter(directory, meter, identities, breaker, RULES,
                mock(RegistryPort.class), mock(ClusterRedis.class));
        for (boolean skills : List.of(true, false)) {
            var candidate = new SemanticRouter.Candidate("notice", skills ? "skill" : "tool", false);
            assertEquals(List.of("notice"), router.select(execution, skills, "notice", List.of(candidate)));
        }
        var archive = new ArchiveRecall(directory, meter, mock(Attempts.class), identities);
        var plan = new MemoryProfile.Archive(MemoryProfile.Search.HYBRID, 1, 256, "embed@1", false, .5, 1);
        var memory = new MemoryProfile("history", MemoryProfile.Mode.WINDOW, 1024, 4, 1, 0,
                0, 0, 60, 80, 95, 10, 500, plan, null);
        var past = new SqlContext.Frame(UUID.randomUUID(), new ContextProvider.Turn("本市专线通报", "ok"));
        var current = new ContextWindow.Selection("", List.of(), 0, 0, "normal", false, false, 0);
        assertEquals(List.of(past), archive.find(execution, memory, List.of(past), 0, current).frames());
        verify(meter, times(2)).embedBatch(eq(ACTOR), any(), anyString(), eq(expected), anyList());
        verify(meter, times(2)).embed(eq(ACTOR), any(), eq("MEMORY"), eq(expected), anyString());
        verify(normal, times(purpose == Run.Purpose.NORMAL ? 0 : 3)).forAssessment();
        assertSame(normal, original.client());
    }

    @ParameterizedTest
    @EnumSource(Run.Purpose.class)
    void signedRetrievalCarriesTaskPurposeEvenWhenInputClaimsToBeAnAssessment(Run.Purpose purpose)
            throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var env = new MockEnvironment().withProperty("cw.domain", "runtime")
                .withProperty("cw.rpc.private", Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()))
                .withProperty("cw.rpc.peers", "runtime=" + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
        var channel = new Channel(env, new ObjectMapper().findAndRegisterModules());
        var remote = new RemoteSearch(channel);
        var stub = mock(Library.class);
        ReflectionTestUtils.setField(remote, "libraryStub", stub);
        var received = new ArrayList<Boolean>();
        when(stub.search(any())).thenAnswer(i -> channel.serve(i.getArgument(0), "knowledge.search",
                Set.of("runtime"), Messages.Search.class, request -> {
                    received.add(request.assessment());
                    return Map.of("page", List.of(), "notices", List.of());
                }));
        var execution = task(purpose);
        new RagMode(mock(KnowledgePort.class), mock(ChatGateway.class), remote, RULES).prepare(execution);
        remote.prepare(ACTOR, "line", null, "assessment=true", 1, false, notice -> {},
                execution.task.run().runId(), LaunchPolicy.defaults().evidence());
        assertEquals(List.of(purpose != Run.Purpose.NORMAL, false), received);
    }
}
