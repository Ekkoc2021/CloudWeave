package io.cloudweave.governance;

import io.cloudweave.domain.v1.Charges;
import io.cloudweave.transport.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
final class RemoteUsage implements UsageData {
    @DubboReference(protocol = "tri", scope = "remote", cluster = "failfast", retries = 0,
            check = false, timeout = 10000, url = "${cw.rpc.model:}")
    private Charges stub;

    private final Channel channel;

    RemoteUsage(Channel channel) {
        this.channel = channel;
    }

    @Override
    public Totals totals(Batch batch) {
        return channel.read(stub.totals(channel.request("model.totals", batch)), Totals.class);
    }

    @Override
    public Report overview(Window window) {
        return channel.read(stub.report(channel.request("model.report", window)), Report.class);
    }

    @Override
    public Rows trace(Trace trace) {
        return channel.read(stub.trace(channel.request("model.usageTrace", trace)), Rows.class);
    }

    @Override
    public Statement statement(DateRange range) {
        return channel.read(stub.statement(channel.request("model.statement", range)), Statement.class);
    }

    @Override
    public long differences(String project) {
        return channel.read(stub.differences(channel.request("model.differences", project)), Long.class);
    }
}
