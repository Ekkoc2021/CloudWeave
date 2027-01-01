package io.cloudweave.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.assessment.AdmissionEvidence;
import io.cloudweave.assessment.UsageEvidence;
import io.cloudweave.domain.v1.Call;
import io.cloudweave.domain.v1.Reply;
import io.cloudweave.runtime.LearningRuns;
import io.cloudweave.runtime.RunStorePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Exercise actual signed Protobuf envelopes and JSON bytes, without a registry, DB or service process. */
class AssessmentWireTest {
    private final Map<String, Channel> channels = new HashMap<>();
    private final Subject owner = new Subject("metro", "console", "owner", Instant.parse("2030-01-01T00:00:00Z"));

    @BeforeEach
    void wire() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var keys = new HashMap<String, KeyPair>();
        var peers = new StringJoiner(",");
        var base64 = Base64.getEncoder();
        for (String domain : List.of("studio", "runtime", "model", "evaluation", "tool")) {
            var pair = generator.generateKeyPair();
            keys.put(domain, pair);
            peers.add(domain + "=" + base64.encodeToString(pair.getPublic().getEncoded()));
        }
        var json = new ObjectMapper().findAndRegisterModules();
        for (var entry : keys.entrySet()) {
            var env = new MockEnvironment().withProperty("cw.domain", entry.getKey())
                    .withProperty("cw.rpc.peers", peers.toString())
                    .withProperty("cw.rpc.private", base64.encodeToString(entry.getValue().getPrivate().getEncoded()));
            channels.put(entry.getKey(), new Channel(env, json));
        }
    }

    @Test
    void onlyThePublishingDomainCanSubmitLockedEvidenceOnce() throws Exception {
        var data = new AssessmentCalls.Admission(owner, new AdmissionEvidence.Request(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));
        var studio = channels.get("studio");
        var evaluation = channels.get("evaluation");
        String action = "evaluation.admission";
        var call = Call.parseFrom(studio.request(action, data).toByteArray());
        var wrongCaller = channels.get("tool").request(action, data);
        var allowed = Set.of("studio");
        assertEquals(403, evaluation.serve(wrongCaller, action, allowed, AssessmentCalls.Admission.class,
                q -> fail("wrong caller")).getStatus());
        var changed = call.toBuilder().setBody(studio.request(action, "other").getBody()).build();
        assertEquals(403, evaluation.serve(changed, action, allowed, AssessmentCalls.Admission.class,
                q -> fail("changed evidence")).getStatus());
        var reply = evaluation.serve(call, action, allowed, AssessmentCalls.Admission.class, data::equals);
        assertTrue(studio.read(Reply.parseFrom(reply.toByteArray()), Boolean.class));
        assertEquals(403, evaluation.serve(call, action, allowed, AssessmentCalls.Admission.class,
                q -> fail("replay")).getStatus());
    }

    @Test
    void examIdentifiersRoundTripWithoutQuestionsInListMode() {
        UUID exam = UUID.randomUUID(), run = UUID.randomUUID();
        var data = new RunCalls.Exams(owner, "line", UUID.randomUUID(), Map.of(exam, run), false);
        var studio = channels.get("studio");
        String action = "runtime.examResults";
        var reply = channels.get("runtime").serve(studio.request(action, data), action,
                Set.of("studio"), RunCalls.Exams.class, request -> {
                    assertEquals(data, request);
                    return List.of(new LearningRuns.Result(request.exams().get(exam), "completed",
                            new String[] {"lookup,inspect", ""}, null));
                });
        var values = studio.read(reply, LearningRuns.Result[].class);
        assertEquals(run, values[0].run());
        assertArrayEquals(new String[] {"lookup,inspect", ""}, values[0].predictions());
        assertNull(values[0].questions());
    }

    @Test
    void costsAndToolArgumentsRemainExactWithoutLeakingPrompts() {
        var evaluation = channels.get("evaluation");
        var charge = new UsageEvidence.Charge(UUID.randomUUID(), "chat", 3, 500, 900,
                9_007_199_254_740_993L, true, true, true);
        assertEquals(charge, evaluation.read(channels.get("model").success(List.of(charge)),
                UsageEvidence.Charge[].class)[0]);
        var task = new RunStorePort.ToolTask(owner.project(), owner.client(), owner.user(),
                owner.until(), "line", UUID.randomUUID(), Map.of("ticket", "T-111"));
        var tool = channels.get("tool");
        var message = channels.get("runtime").success(task);
        assertFalse(message.getBody().toStringUtf8().contains("message"));
        assertFalse(message.getBody().toStringUtf8().contains("answer"));
        assertEquals(task, tool.read(message, RunStorePort.ToolTask.class));
    }
}
