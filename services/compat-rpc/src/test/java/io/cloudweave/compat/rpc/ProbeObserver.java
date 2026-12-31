package io.cloudweave.compat.rpc;

import io.cloudweave.probe.v1.Delta;
import io.cloudweave.probe.v1.ProbeRequest;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.dubbo.common.stream.ClientCallStreamObserver;
import org.apache.dubbo.common.stream.ClientResponseObserver;

final class ProbeObserver implements ClientResponseObserver<ProbeRequest, Delta> {
    final List<Delta> frames = new CopyOnWriteArrayList<>();
    final CompletableFuture<Delta> first = new CompletableFuture<>();
    final CompletableFuture<Void> end = new CompletableFuture<>();
    volatile ClientCallStreamObserver<ProbeRequest> call;

    @Override
    public void beforeStart(ClientCallStreamObserver<ProbeRequest> request) {
        call = request;
    }

    @Override
    public void onNext(Delta frame) {
        frames.add(frame);
        first.complete(frame);
    }

    @Override
    public void onCompleted() {
        end.complete(null);
    }

    @Override
    public void onError(Throwable failure) {
        first.completeExceptionally(failure);
        end.completeExceptionally(failure);
    }
}
