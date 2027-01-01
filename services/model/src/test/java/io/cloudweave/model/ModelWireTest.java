package io.cloudweave.model;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.domain.v1.Call;
import io.cloudweave.domain.v1.DubboModelsTriple.ModelsImplBase;
import io.cloudweave.domain.v1.Reply;
import io.cloudweave.governance.BillingPort;
import io.cloudweave.governance.Quota;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Identities;
import io.cloudweave.resilience.ResiliencePolicy.Failure;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.Subject;

import org.apache.dubbo.common.stream.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.client.MockClientHttpResponse;

import java.io.IOException;
import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** Signed protobuf envelopes and actual Spring AI messages. The provider and network are synthetic. */
class ModelWireTest {
    private static final Actor ACTOR =
            new Actor("telecom", "session", "member", true, Set.of(), Set.of());
    private static final ModelProfile CHAT = new ModelProfile(
            "实验", ModelProfile.Kind.CHAT, "test", "chat", null, 256, true, true, true);
    private static final ModelProfile EMBED = new ModelProfile(
            "向量", ModelProfile.Kind.EMBEDDING, "test", "vector", null, null, false, false);
    private static final List<Message> TURNS = List.of(new SystemMessage("限定范围"), new UserMessage("专线"));

    private final Identities identities = mock(Identities.class);
    private final ModelDirectory directory = mock(ModelDirectory.class);
    private final ModelPort backend = mock(ModelPort.class);
    private Channel caller;
    private ModelServing service;
    private ModelPort model;
    private Consumer<String> thoughts;
    private BiConsumer<Integer, Integer> usage;
    private final ModelsImplBase stub = new ModelsImplBase() {
        public Reply embed(Call call) {
            return service.embed(call);
        }

        public Reply decide(Call call) {
            return service.decide(call);
        }

        public void generate(Call call, StreamObserver<Reply> stream) {
            Thread.startVirtualThread(() -> {
                try {
                    service.generate(call, stream);
                } catch (Throwable error) {
                    stream.onError(error);
                }
            });
        }
    };

    @BeforeEach
    void connect() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519");
        var runtime = keys.generateKeyPair();
        var provider = keys.generateKeyPair();
        var peers = "runtime=" + encoded(runtime.getPublic()) + ",model=" + encoded(provider.getPublic());
        caller = channel("runtime", runtime, peers);
        service = new ModelServing(channel("model", provider, peers), directory, identities);
        when(identities.resolve("telecom", "session", "member", null)).thenReturn(ACTOR);
        when(directory.target(ACTOR, "chat@1", CHAT.kind())).thenReturn(new ModelDirectory.Target(CHAT, backend));
        when(directory.target(ACTOR, null, EMBED.kind())).thenReturn(new ModelDirectory.Target(EMBED, backend));
        when(backend.observed(any())).thenAnswer(invocation -> {
            usage = invocation.getArgument(0);
            return backend;
        });
        when(backend.withThinking(any())).thenAnswer(invocation -> {
            thoughts = invocation.getArgument(0);
            return backend;
        });
        model = RemoteModel.create(stub, caller, ACTOR, "chat@1", CHAT);
    }

    @Test void assessmentLaneTravelsWithSignedTaskInsteadOfUserPrompt() {
        when(backend.forAssessment()).thenReturn(backend);
        when(backend.decide(any(),any())).thenReturn(new AssistantMessage("ok"));
        assertEquals("ok", model.forAssessment().observed((a,b)->{}).decide(TURNS,List.of()).getText());
        verify(backend,times(1)).forAssessment();
    }

    private static String encoded(java.security.Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    private static BillingPort.Reservation ticket(ModelProfile profile) {
        var request = new BillingPort.Request(ACTOR.project(), UUID.randomUUID(), "TEST",
                profile.provider() + "/" + profile.model(), 7, 33);
        return new BillingPort.Reservation(UUID.randomUUID(), request, new Quota.Rate(1, 1),
                java.time.LocalDate.now(), 40L, null, true);
    }

    @Test void verifiedPreDispatchRefusalRefundsTheSameTicketOnly() {
        var ledger = mock(BillingPort.class);
        var ticket = ticket(CHAT);
        when(backend.stream(any(), any())).thenAnswer(call -> {
            MeasuredCall.notSent(usage);
            throw new Fault(429, "PROVIDER_PROJECT_LIMIT", "capacity");
        });
        assertThrows(RuntimeException.class, () -> new MeasuredCall(ledger)
                .call(ticket, model, port -> port.stream(TURNS, text -> fail())));
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ledger).cancel(eq(ticket), anyLong(), captured.capture());
        verifyNoMoreInteractions(ledger);
        var proof = captured.getValue();
        var expected = BillingPort.Refusal.of(ticket);
        assertTrue(caller.attests(proof, "model", "model.notSent", expected));
        assertFalse(caller.attests(proof, "model", "model.notSent", BillingPort.Refusal.of(ticket(CHAT))));
        assertFalse(caller.attests(proof, "model", "model.notSent",
                new BillingPort.Refusal(ticket.id(), "other", expected.model())));
        assertFalse(caller.attests(proof, "model", "model.notSent",
                new BillingPort.Refusal(ticket.id(), expected.project(), "other")));
        assertFalse(caller.attests("invalid", "model", "model.notSent", expected));
        var wrongIssuer = Base64.getEncoder().encodeToString(caller.request("model.notSent", expected).toByteArray());
        assertFalse(caller.attests(wrongIssuer, "model", "model.notSent", expected));
    }

    @Test void unaryRefusalCoversDecisionAndEmbedding() {
        var ledger = mock(BillingPort.class);
        var chatTicket = ticket(CHAT);
        var embeddingTicket = ticket(EMBED);
        org.mockito.stubbing.Answer<Object> reject = call -> {
            MeasuredCall.notSent(usage);
            throw new Fault(503, "MODEL_POOL_EMPTY", "capacity");
        };
        when(backend.decide(any(), any())).thenAnswer(reject);
        when(backend.embedBatch(any())).thenAnswer(reject);
        var embedding = RemoteModel.create(stub, caller, ACTOR, null, EMBED);
        var meter = new MeasuredCall(ledger);
        assertThrows(RuntimeException.class, () -> meter.call(chatTicket, model, port -> port.decide(TURNS, List.of())));
        assertThrows(RuntimeException.class, () -> meter.call(embeddingTicket, embedding, port -> port.embed("hello")));
        verify(ledger).cancel(eq(chatTicket), anyLong(), anyString());
        verify(ledger).cancel(eq(embeddingTicket), anyLong(), anyString());
        verifyNoMoreInteractions(ledger);
    }

    @Test void statusCodeWithoutProofAndPartialOutputRemainChargeable() {
        var ledger = mock(BillingPort.class);
        var ticket = ticket(CHAT);
        when(backend.stream(any(), any())).thenAnswer(call -> {
            throw new Fault(429, "PROVIDER_PROJECT_LIMIT", "capacity");
        }).thenAnswer(call -> {
            call.<Consumer<String>>getArgument(1).accept("part");
            MeasuredCall.notSent(usage);
            throw limited();
        }).thenAnswer(call -> {
            thoughts.accept("part");
            MeasuredCall.notSent(usage);
            throw limited();
        }).thenAnswer(call -> {
            usage.accept(11, 1);
            MeasuredCall.notSent(usage);
            throw limited();
        });
        var meter = new MeasuredCall(ledger);
        for (int i = 0; i < 4; i++) {
            assertThrows(RuntimeException.class, () -> meter.call(ticket, model.withThinking(text -> {}),
                    port -> port.stream(TURNS, text -> {})));
        }
        verify(ledger, times(3)).settle(eq(ticket), eq(7), eq(33), eq(false), eq(false), anyLong());
        verify(ledger).settle(eq(ticket), eq(11), eq(1), eq(true), eq(false), anyLong());
        verifyNoMoreInteractions(ledger);
    }

    private static Channel channel(String name, KeyPair pair, String peers) throws Exception {
        var env = new MockEnvironment().withProperty("cw.domain", name)
                .withProperty("cw.rpc.private", encoded(pair.getPrivate())).withProperty("cw.rpc.peers", peers);
        return new Channel(env, new ObjectMapper().findAndRegisterModules());
    }

    @Test
    void answerArrivesBeforeCompletionAndReceiptsStayOnExecutionThread() {
        var received = new CountDownLatch(1);
        var events = new ArrayList<String>();
        Thread execution = Thread.currentThread();
        when(backend.stream(any(), any())).thenAnswer(call -> {
            Consumer<String> delta = call.getArgument(1);
            thoughts.accept("观察");
            delta.accept("本");
            if (!received.await(3, TimeUnit.SECONDS)) throw Fault.conflict("流未及时到达");
            delta.accept("地");
            usage.accept(12, 3);
            usage.accept(0, 0);
            return "本地";
        });
        var attempt = model.withThinking(events::add).observed((a, b) -> {
            assertSame(execution, Thread.currentThread());
            events.add(a + "/" + b);
        });
        assertEquals("本地", attempt.stream(TURNS, text -> {
            assertSame(execution, Thread.currentThread());
            events.add(text);
            received.countDown();
        }));
        assertEquals(List.of("观察", "本", "地", "12/3"), events);
        verify(identities).resolve("telecom", "session", "member", null);
    }

    @Test
    void toolDeclarationsCannotExecuteAndContinuationSurvivesBothDirections() {
        var requested = new AssistantMessage.ToolCall("id", "function", "lookup", "{}");
        var synthetic = AssistantMessage.builder().content("").toolCalls(List.of(requested))
                .properties(ContinuationCodec.continuationState("state")).build();
        var schema = new ModelWire.Schema("lookup", "查工单", "{\"type\":\"object\"}");
        var events = new ArrayList<String>();
        when(backend.decide(any(), any())).thenAnswer(call -> {
            List<ToolCallback> tools = call.getArgument(1);
            assertEquals(schema, ModelWire.Schema.from(tools.getFirst()));
            assertThrows(Fault.class, () -> tools.getFirst().call("{}"));
            thoughts.accept("计划");
            return synthetic;
        }).thenAnswer(call -> {
            List<Message> turns = call.getArgument(0);
            var prior = (AssistantMessage) turns.getFirst();
            assertEquals("state", ThinkingChat.continuation(prior));
            var result = (ToolResponseMessage) turns.getLast();
            assertEquals("已完成", result.getResponses().getFirst().responseData());
            return new AssistantMessage("完成");
        });
        var first = model.withThinking(events::add).decide(TURNS, List.of(schema.declaration()));
        assertEquals(List.of("计划"), events);
        assertEquals(List.of(requested), first.getToolCalls());
        assertEquals("state", ThinkingChat.continuation(first));
        var tool = new ToolResponseMessage.ToolResponse("id", "lookup", "已完成");
        var feedback = ToolResponseMessage.builder().responses(List.of(tool)).build();
        assertEquals("完成", model.decide(List.of(first, feedback), List.of()).getText());
        verify(backend, times(1)).withThinking(any());
    }

    @Test
    void embeddingBatchRetainsOrderAndUsage() {
        when(backend.embedBatch(List.of("甲", "乙"))).thenAnswer(call -> {
            usage.accept(8, 0);
            return List.of(new float[] {0.25f}, new float[] {-2.5f});
        });
        when(backend.embedBatch(List.of("甲"))).thenReturn(List.of(new float[] {0.25f}));
        var bills = new ArrayList<String>();
        var vectors = RemoteModel.create(stub, caller, ACTOR, null, EMBED)
                .observed((in, out) -> bills.add(in + "/" + out));
        assertEquals("vector", vectors.embeddingModel());
        var batch = vectors.embedBatch(List.of("甲", "乙"));
        assertArrayEquals(new float[] {-2.5f}, batch.getLast());
        assertArrayEquals(batch.getFirst(), vectors.embed("甲"));
        assertEquals(List.of("8/0"), bills);
    }

    @Test
    void retriesKeepProviderCategoryDelayAndPartialUsage() {
        var partial = new ArrayList<String>();
        when(backend.stream(any(), any())).thenAnswer(call -> {
            usage.accept(19, 1);
            throw limited();
        });
        var attempt = model.observed((a, b) -> partial.add(a + "/" + b));
        var error = assertThrows(RuntimeException.class, () -> attempt.stream(TURNS, ignored -> fail()));
        var problem = ProviderErrors.classify(error);
        assertEquals(Failure.RATE_LIMIT, problem.reason());
        assertEquals(3000, problem.delayMs());
        assertEquals("MODEL_RATE_LIMIT", problem.fault().code);
        assertEquals(List.of("19/1"), partial);
        assertFalse(error.toString().contains("provider-body"));
    }

    private static RuntimeException limited() throws IOException {
        var response = new MockClientHttpResponse("provider-body".getBytes(), HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, "3");
        try {
            ProviderErrors.handler().handleError(URI.create("https://example.invalid"), HttpMethod.POST, response);
            throw new AssertionError("429 should fail");
        } catch (RuntimeException failure) {
            return failure;
        }
    }

    @Test
    void changedModelAndRevokedGrantNeverReachProvider() {
        var other = RemoteModel.create(stub, caller, ACTOR, "chat@1", EMBED);
        assertEquals(409, assertThrows(Fault.class, () -> other.decide(TURNS, List.of())).status);
        when(identities.resolve("telecom", "session", "member", null)).thenThrow(Fault.forbidden());
        assertEquals(403, assertThrows(Fault.class, () -> model.stream(TURNS, ignored -> fail())).status);
        verifyNoInteractions(backend);
    }

    @Test
    void missingTerminalFrameCannotSucceed() {
        var cut = new ModelsImplBase() {
            public void generate(Call request, StreamObserver<Reply> response) {
                response.onCompleted();
            }
        };
        var remote = RemoteModel.create(cut, caller, ACTOR, "chat@1", CHAT);
        assertEquals("MODEL_PROTOCOL", assertThrows(Fault.class, () -> remote.stream(TURNS, ignored -> fail())).code);
    }

    @Test
    void replayedAndMisroutedRequestNeverIssueSecondEmbedding() {
        var target = new ModelWire.Target(Subject.of(ACTOR), null, EMBED);
        var call = caller.request("model.embed", new ModelWire.Embedding(target, List.of("甲")));
        when(backend.embedBatch(List.of("甲"))).thenReturn(List.of(new float[] {1.0f}));
        assertEquals(403, service.decide(call).getStatus());
        assertEquals(200, service.embed(call).getStatus());
        assertEquals(403, service.embed(call).getStatus());
        verify(backend, times(1)).embedBatch(List.of("甲"));
    }
}
