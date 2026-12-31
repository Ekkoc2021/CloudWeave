package io.cloudweave.compat.rpc;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.cloudweave.probe.v1.Delta;
import io.cloudweave.probe.v1.ProbeRequest;
import io.cloudweave.probe.v1.RuntimeProbe;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.model.BranchType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.context.ConfigurableApplicationContext;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TripleTransportTest {
    private final int port = Integer.getInteger("cw.probe.port", 20901);
    private Process provider;
    private ConfigurableApplicationContext consumer;
    private RuntimeProbe client;

    @BeforeAll
    void start() throws Exception {
        Path log = Path.of("target", "probe-provider.log").toAbsolutePath();
        Files.createDirectories(log.getParent());
        var child = new ProcessBuilder(
                        ProcessHandle.current().info().command().orElseThrow(),
                        "-Djava.net.preferIPv4Stack=true",
                        "-cp",
                        System.getProperty("java.class.path"),
                        ProbeApplications.Provider.class.getName(),
                        Integer.toString(port))
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        // Do not forward database/model credentials to the RPC provider.
        var allowed = Set.of("SYSTEMROOT", "WINDIR", "PATH", "TMP", "TEMP", "TMPDIR", "LANG", "LC_ALL",
                "HOME", "USERPROFILE", "CW_PROBE_NACOS_PORT", "DUBBO_REGISTRY_USERNAME",
                "DUBBO_REGISTRY_PASSWORD");
        child.environment().keySet().removeIf(key -> !allowed.contains(key.toUpperCase(Locale.ROOT)));
        provider = child.start();
        long deadline = System.nanoTime() + SECONDS.toNanos(45);
        while (!Files.readString(log).contains("CW_PROBE_READY")) {
            if (!provider.isAlive() || System.nanoTime() > deadline)
                throw new IllegalStateException("Provider did not start. See " + log);
            TimeUnit.MILLISECONDS.sleep(100);
        }
        consumer = ProbeApplications.start(false, port);
        client = consumer.getBean(ProbeApplications.Consumer.class).client;
    }

    @AfterAll
    void stop() throws Exception {
        try {
            if (consumer != null) consumer.close();
        } finally {
            if (provider != null) {
                provider.getOutputStream().close();
                if (!provider.waitFor(25, SECONDS)) {
                    provider.destroyForcibly().waitFor(5, SECONDS);
                    throw new IllegalStateException("Provider did not shut down cleanly");
                }
                assertThat(provider.exitValue()).isZero();
            }
        }
    }

    @Test
    void unaryCrossesProcessBoundaryAndTraceDoesNotLeak() {
        var request = request("line-001", ProbeRequest.Scenario.NORMAL);
        RpcContext.getClientAttachment().setAttachment("cw-probe-trace", "probe-a");
        try {
            var reply = client.inspect(request);
            assertThat(reply.getRunId()).isEqualTo(request.getRunId());
            assertThat(reply.getProviderPid()).isEqualTo(provider.pid());
            assertThat(reply.getTraceId()).isEqualTo("probe-a");
        } finally {
            RpcContext.removeClientAttachment();
        }
        assertThat(client.inspect(request).getTraceId()).isEmpty();
    }

    @Test
    void propagatesSyntheticTransactionIdAndClearsContext() {
        var request = request("line-005", ProbeRequest.Scenario.NORMAL);
        // No Seata server is contacted here. The test exercises RPC propagation, not commit.
        String xid = "127.0.0.1:8091:86001";
        assertThat(RootContext.getXID()).isNull();
        long worker;
        RootContext.bind(xid);
        try {
            RootContext.bindBranchType(BranchType.TCC);
            var bound = client.inspect(request);
            assertThat(bound.getProbeXid()).isEqualTo(xid);
            assertThat(bound.getTcc()).isTrue();
            worker = bound.getThreadId();
            assertThat(RootContext.getXID()).isEqualTo(xid);
            assertThat(RootContext.getBranchType()).isEqualTo(BranchType.TCC);
        } finally {
            RootContext.unbindBranchType();
            RootContext.unbind();
        }
        var next = client.inspect(request);
        assertThat(next.getThreadId()).isEqualTo(worker);
        assertThat(next.getProbeXid()).isEmpty();
        assertThat(next.getTcc()).isFalse();
        assertThat(RootContext.getXID()).isNull();
    }

    @Test
    void streamsOrderedTypedUtf8Deltas() throws Exception {
        var observer = new ProbeObserver();
        client.generate(request("line-002", ProbeRequest.Scenario.NORMAL), observer);
        observer.end.get(6, SECONDS);
        assertThat(observer.frames).extracting(Delta::getRunId).containsOnly("line-002");
        assertThat(observer.frames).extracting(Delta::getSequence).containsExactly(1, 2, 3);
        assertThat(observer.frames)
                .extracting(Delta::getKind)
                .containsExactly(Delta.Kind.EXECUTION, Delta.Kind.ANSWER, Delta.Kind.ANSWER);
        assertThat(observer.frames)
                .extracting(Delta::getText)
                .containsExactly("引用已核验", "东区金标", "修复目标为 4 小时");
    }

    @Test
    void errorAfterFirstFrameDoesNotReplay() {
        var observer = new ProbeObserver();
        client.generate(request("line-003", ProbeRequest.Scenario.FAIL_AFTER_FIRST), observer);
        var failure = assertThrows(ExecutionException.class, () -> observer.end.get(6, SECONDS));
        assertThat(failure.getCause()).hasMessageContaining("PROBE_UPSTREAM_FAILED");
        assertThat(observer.frames).extracting(Delta::getSequence).containsExactly(1);
    }

    @Test
    void cancellationReachesProvider() throws Exception {
        var request = request("line-004", ProbeRequest.Scenario.WAIT_FOR_CANCEL);
        var observer = new ProbeObserver();
        client.generate(request, observer);
        assertThat(observer.first.get(5, SECONDS).getKind()).isEqualTo(Delta.Kind.EXECUTION);
        assertThat(observer.call).isNotNull();
        observer.call.onError(new CancellationException("cancel test stream"));
        long deadline = System.nanoTime() + SECONDS.toNanos(3);
        while (!client.inspect(request).getCancelled()) {
            if (System.nanoTime() > deadline) throw new AssertionError("No provider cancellation");
            TimeUnit.MILLISECONDS.sleep(60);
        }
        assertThat(observer.frames).hasSize(1);
    }

    private static ProbeRequest request(String id, ProbeRequest.Scenario scenario) {
        return ProbeRequest.newBuilder().setRunId(id).setScenario(scenario).build();
    }
}
