package io.cloudweave.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import java.security.KeyPairGenerator;
import java.util.*;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.*;

class BoundaryTest {
    @Test
    void transportFailureDoesNotLeakProviderOrEncourageBlindRetry() {
        var result = new RpcFailures().unavailable(new org.apache.dubbo.rpc.RpcException("secret-target"));
        assertThat(result.getStatusCode().value()).isEqualTo(503);
        var problem = Objects.requireNonNull(result.getBody());
        assertThat(problem.code()).isEqualTo("DOMAIN_UNAVAILABLE");
        assertThat(problem.retryable()).isFalse();
        assertThat(problem.message()).doesNotContain("secret-target");
    }

    @Test
    void bindingReplayAndCallerAreCheckedBeforeInvocation() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var encoder = Base64.getEncoder();
        var env = new MockEnvironment().withProperty("cw.domain", "runtime")
                .withProperty("cw.rpc.private", encoder.encodeToString(keys.getPrivate().getEncoded()))
                .withProperty("cw.rpc.peers", "runtime=" + encoder.encodeToString(keys.getPublic().getEncoded()));
        var channel = new Channel(env, new ObjectMapper());
        var call = channel.request("studio.version", "v1");
        var allowed = Set.of("runtime");
        Function<String, String> identity = value -> value;
        assertThat(channel.serve(call, "studio.version", Set.of("iam"), String.class, identity).getStatus()).isEqualTo(403);
        assertThat(channel.serve(call, "model.ready", allowed, String.class, identity).getStatus()).isEqualTo(403);
        var changed = call.toBuilder().setBody(com.google.protobuf.ByteString.copyFromUtf8("null")).build();
        assertThat(channel.serve(changed, "studio.version", allowed, String.class, identity).getStatus()).isEqualTo(403);
        assertThat(channel.read(channel.serve(call, "studio.version", allowed, String.class, identity),
                String.class)).isEqualTo("v1");
        var replay = channel.serve(call, "studio.version", allowed, String.class, identity);
        assertThatThrownBy(() -> channel.read(replay, String.class)).isInstanceOf(Fault.class);
    }

    @Test
    void unassignedSurfaceFailsClosedAndPlaceholderAliasesDoNotChangeOwner() throws Exception {
        var studio = Ownership.Boundary.load("studio");
        var iam = Ownership.Boundary.load("iam");
        assertThat(studio.owns("GET /v1/agents")).isTrue();
        assertThat(iam.owns("GET /v1/agents")).isFalse();
        assertThat(studio.owns("GET /v1/agents/{key}/contract"))
                .isEqualTo(studio.owns("GET /v1/agents/{agentKey}/contract"));
        assertThatThrownBy(() -> studio.owns("GET /unassigned")).isInstanceOf(IllegalStateException.class);
    }
}
