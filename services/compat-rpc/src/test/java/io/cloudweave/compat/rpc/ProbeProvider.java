package io.cloudweave.compat.rpc;

import io.cloudweave.probe.v1.Delta;
import io.cloudweave.probe.v1.DubboRuntimeProbeTriple.RuntimeProbeImplBase;
import io.cloudweave.probe.v1.ProbeReceipt;
import io.cloudweave.probe.v1.ProbeRequest;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.seata.core.context.RootContext;
import org.apache.seata.core.model.BranchType;

/** Synthetic transport fixture. No model calls, credentials, or customer data. */
final class ProbeProvider extends RuntimeProbeImplBase {
    private final Set<String> cancelled = ConcurrentHashMap.newKeySet();

    @Override
    public ProbeReceipt inspect(ProbeRequest request) {
        String traceId = RpcContext.getServerAttachment().getAttachment("cw-probe-trace");
        return ProbeReceipt.newBuilder()
                .setRunId(request.getRunId())
                .setProviderPid(ProcessHandle.current().pid())
                .setTraceId(Objects.requireNonNullElse(traceId, ""))
                .setCancelled(cancelled.contains(request.getRunId()))
                .setProbeXid(Objects.requireNonNullElse(RootContext.getXID(), ""))
                .setTcc(RootContext.getBranchType() == BranchType.TCC)
                .setThreadId(Thread.currentThread().threadId())
                .build();
    }

    @Override
    public void generate(ProbeRequest request, StreamObserver<Delta> observer) {
        String runId = request.getRunId();
        if (request.getScenario() == ProbeRequest.Scenario.WAIT_FOR_CANCEL) {
            // Register before sending the first frame so an immediate reset cannot race the listener.
            RpcContext.getCancellationContext().addListener(ignored -> cancelled.add(runId));
        }
        observer.onNext(delta(runId, 1, Delta.Kind.EXECUTION, "引用已核验"));
        switch (request.getScenario()) {
            case NORMAL -> {
                observer.onNext(delta(runId, 2, Delta.Kind.ANSWER, "东区金标"));
                observer.onNext(delta(runId, 3, Delta.Kind.ANSWER, "修复目标为 4 小时"));
                observer.onCompleted();
            }
            case WAIT_FOR_CANCEL -> {
                // Intentionally leave the call open, with no blocking thread.
            }
            case FAIL_AFTER_FIRST, UNRECOGNIZED ->
                    observer.onError(new IllegalStateException("PROBE_UPSTREAM_FAILED"));
        }
    }

    private static Delta delta(String id, int sequence, Delta.Kind kind, String text) {
        return Delta.newBuilder().setRunId(id).setSequence(sequence).setKind(kind).setText(text).build();
    }
}
