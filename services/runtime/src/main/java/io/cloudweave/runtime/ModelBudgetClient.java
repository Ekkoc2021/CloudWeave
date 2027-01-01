package io.cloudweave.runtime;

import io.cloudweave.reservation.ModelReservations;
import io.cloudweave.reservation.RuntimeReservationsConfig;
import io.cloudweave.transport.*;
import org.apache.seata.core.context.RootContext;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
@Import(RuntimeReservationsConfig.class)
public class ModelBudgetClient implements ModelReservations {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 3500, url = "${cw.rpc.model:}")
    private io.cloudweave.domain.v1.Reservations reservationsStub;

    private final Channel channel;

    public ModelBudgetClient(Channel channel) { this.channel = channel; }

    @Override
    public boolean prepare(String project, UUID run, long tokens) {
        var command = new Messages.Reservation(project, run, tokens, null);
        var xid = Objects.requireNonNull(RootContext.getXID(), "No active reservation");
        return channel.read(reservationsStub.prepare(channel.request("model.prepare", command, xid)), Boolean.class);
    }

    @Override
    public boolean ready(String project, UUID run, String xid) {
        var query = new Messages.Reservation(project, run, 0, xid);
        return channel.read(reservationsStub.ready(channel.request("model.ready", query)), Boolean.class);
    }

    @Override
    public boolean release(String project, UUID run, String xid) {
        var command = new Messages.Reservation(project, run, 0, xid);
        return channel.read(reservationsStub.release(channel.request("model.release", command)), Boolean.class);
    }
}
