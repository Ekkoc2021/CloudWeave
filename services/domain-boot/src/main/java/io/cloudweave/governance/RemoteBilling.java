package io.cloudweave.governance;

import io.cloudweave.domain.v1.Charges;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
        "'${cw.domain}' == 'runtime' or '${cw.domain}' == 'knowledge'")
final class RemoteBilling implements BillingPort, Delivery.Handler<BillingPort.Settlement> {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 10000, url = "${cw.rpc.model:}")
    private Charges stub;

    private final Channel channel;
    private final Delivery delivery;
    private final TransactionTemplate recovery;

    RemoteBilling(Channel channel, Delivery delivery, PlatformTransactionManager manager) {
        this.channel = channel;
        this.delivery = delivery;
        this.recovery = new TransactionTemplate(manager);
        recovery.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public Reservation reserve(Request request, Reservation previous) {
        long start = System.nanoTime();
        var result = channel.read(stub.reserve(channel.request("model.reserve", new Book(request, previous))),
                GovernanceWire.Receipt.class);
        attach(true, start, result.timing());
        return result.reservation();
    }

    @Override
    public void settle(Reservation ticket, int input, int output, boolean reported, boolean ok, long elapsedMs) {
        deliver(new Settlement(ticket, input, output, reported, ok, elapsedMs));
    }

    @Override
    public void cancel(Reservation ticket, long elapsedMs, String proof) {
        if (proof == null) throw io.cloudweave.common.Fault.forbidden();
        deliver(new Settlement(ticket, 0, 0, false, false, elapsedMs, proof));
    }

    private void deliver(Settlement command) {
        try {
            send(command);
        } catch (RuntimeException failure) {
            if (failure instanceof io.cloudweave.common.Fault fault && fault.status < 500) throw failure;
            // A reply can be lost after the debit. Replay the same ticket, never issue a second reservation.
            recovery.executeWithoutResult(tx -> delivery.enqueue(topic(), command));
            throw failure;
        }
    }

    @Override
    public String topic() { return "model.settle"; }

    @Override
    public Class<Settlement> type() { return Settlement.class; }

    @Override
    public void send(Settlement command) {
        long start = System.nanoTime();
        var result = channel.read(stub.settle(channel.request(topic(), command)), GovernanceWire.Receipt.class);
        attach(false, start, result.timing());
    }

    private void attach(boolean book, long start, Map<String,Long> timing) {
        long elapsed = System.nanoTime() - start;
        if (timing.containsKey("peakLockUs")) {
            long finish = timing.getOrDefault("peakFinishUs", -1L);
            RunProbe.measure(book, elapsed, timing.get("peakLockUs"), timing.get("peakServerUs"),
                    finish < 0 ? -1L : finish * 1000L);
        } else RunProbe.billing(elapsed);
    }
}
