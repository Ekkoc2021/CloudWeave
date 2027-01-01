package io.cloudweave.evaluation;

import io.cloudweave.runtime.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class EvaluationRuns implements AssessmentEvidence {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 14000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.Runs runsStub;
    private final Channel channel;

    public EvaluationRuns(Channel channel) { this.channel = channel; }

    @Override
    public Summary capture(Actor actor, UUID job, int position, UUID run, boolean judge) {
        var request = new CaptureRequest(Subject.of(actor), job, position, run, judge);
        return channel.read(runsStub.capture(channel.request(CaptureRequest.ACTION, request)), Summary.class);
    }
}
