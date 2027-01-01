package io.cloudweave.governance;

import io.cloudweave.domain.v1.Charges;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
final class ProjectRateDelivery implements QuotaPolicyGuard, Delivery.Handler<BillingPort.Rate> {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 10000, url = "${cw.rpc.model:}")
    private Charges stub;

    private final Channel channel;

    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 15000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.AdmissionControl admission;

    private final Delivery delivery;

    ProjectRateDelivery(Channel channel, Delivery delivery) {
        this.channel = channel;
        this.delivery = delivery;
    }

    @Override
    public void check(String project, Quota quota) {
        if (quota.windowMode() == WindowMode.DIRECT || quota.windowMode() == WindowMode.VERIFY) return;
        var request = new GovernanceWire.Policy(project, quota);
        channel.read(admission.check(channel.request("runtime.windowCheck", request)), Boolean.class);
    }

    @Override
    public void projectRate(String project, long revision, Quota quota) {
        delivery.enqueue(topic(), new BillingPort.Rate(project, revision, quota));
    }

    @Override
    public String topic() { return "model.projectRate"; }

    @Override
    public Class<BillingPort.Rate> type() { return BillingPort.Rate.class; }

    @Override
    public void send(BillingPort.Rate rate) {
        channel.read(stub.rate(channel.request(topic(), rate)), Boolean.class);
    }
}
