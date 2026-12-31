package io.cloudweave.evaluation;

import io.cloudweave.runtime.*;
import io.cloudweave.identity.Actor;
import io.cloudweave.transport.*;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class EvaluationRuns implements RunStore.EvaluationAdmission, AssessmentEvidence {
    @org.apache.dubbo.config.annotation.DubboReference(protocol = "tri", scope = "remote",
            cluster = "failfast", check = false, retries = 0, timeout = 14000, url = "${cw.rpc.runtime:}")
    private io.cloudweave.domain.v1.Runs runsStub;
    private final Channel channel;

    public EvaluationRuns(Channel channel) { this.channel = channel; }

    @Override
    public Run evaluate(Actor actor, String key, UUID release, UUID job, int position, Run.Input input, boolean judge) {
        var request = new Messages.Evaluate(Subject.of(actor), key, release, job, position, input, judge);
        return channel.read(runsStub.evaluate(channel.request("runtime.evaluate", request)), Run.class);
    }

    @Override
    public Summary capture(Actor actor, UUID job, int position, UUID run, boolean judge) {
        var request = new CaptureRequest(Subject.of(actor), job, position, run, judge);
        return channel.read(runsStub.capture(channel.request(CaptureRequest.ACTION, request)), Summary.class);
    }
}
