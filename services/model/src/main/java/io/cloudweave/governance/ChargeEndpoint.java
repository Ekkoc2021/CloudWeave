package io.cloudweave.governance;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.DomainApplication;
import io.cloudweave.transport.GovernanceWire.Receipt;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;

import java.util.Set;

@Configuration(proxyBeanMethods = false)
class ChargeEndpoint {
    private static final Set<String> CALLERS = Set.of("runtime","knowledge");
    private static final Set<String> RUNTIME = Set.of("runtime");

    @Bean
    ServiceBean<Charges> modelCharges(ApplicationContext context, Channel channel,
                                      UsageData usage, InferenceMeter meter, RateProjection rates) {
        return DomainApplication.expose(context, Charges.class, new DubboChargesTriple.ChargesImplBase() {
            @Override
            public Reply reserve(Call call) {
                return channel.serve(call, "model.reserve", CALLERS, BillingPort.Book.class, cmd -> {
                    try (var probe = RunProbe.begin()) {
                        return new Receipt(meter.book(cmd), RunProbe.snapshot());
                    }
                });
            }

            @Override
            public Reply settle(Call call) {
                return channel.serve(call, "model.settle", CALLERS, BillingPort.Settlement.class, cmd -> {
                    try (var probe = RunProbe.begin()) {
                        meter.settle(cmd, (proof, expected) ->
                                channel.attests(proof, "model", "model.notSent", expected));
                        return new Receipt(null, RunProbe.snapshot());
                    }
                });
            }

            @Override
            public Reply rate(Call call) {
                return channel.serve(call, "model.projectRate", Set.of("studio"), BillingPort.Rate.class, rates::apply);
            }

            @Override
            public Reply totals(Call call) {
                return channel.serve(call, "model.totals", RUNTIME, UsageData.Batch.class, usage::totals);
            }

            @Override
            public Reply report(Call call) {
                return channel.serve(call, "model.report", RUNTIME, UsageData.Window.class, usage::overview);
            }

            @Override
            public Reply trace(Call call) {
                return channel.serve(call, "model.usageTrace", RUNTIME, UsageData.Trace.class, usage::trace);
            }

            @Override
            public Reply statement(Call call) {
                return channel.serve(call, "model.statement", RUNTIME, UsageData.DateRange.class, usage::statement);
            }

            @Override
            public Reply differences(Call call) {
                return channel.serve(call, "model.differences", RUNTIME, String.class, usage::differences);
            }
        });
    }
}
