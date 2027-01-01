package io.cloudweave.model;

import static io.cloudweave.model.ModelWire.*;

import io.cloudweave.common.Fault;
import io.cloudweave.domain.v1.Call;
import io.cloudweave.domain.v1.Reply;
import io.cloudweave.identity.Identities;
import io.cloudweave.governance.BillingPort;
import io.cloudweave.transport.Channel;

import org.apache.dubbo.common.stream.StreamObserver;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.Base64;
import java.util.function.Consumer;

/** The model service owns provider credentials and validates the grant and model on every call. */
@Component
public final class ModelServing {
    private static final Set<String> CALLERS =
            Set.of("iam", "studio", "runtime", "knowledge", "tool", "evaluation");

    private final Channel channel;
    private final ModelDirectory directory;
    private final Identities identities;

    public ModelServing(Channel channel, ModelDirectory directory, Identities identities) {
        this.channel = channel;
        this.directory = directory;
        this.identities = identities;
    }

    private ModelPort local(Call call, Target target, ModelProfile.Kind kind) {
        var actor = target.subject().resolve(identities);
        var bound = directory.target(actor, target.ref(), kind);
        if (!bound.profile().equals(target.expected())) throw Fault.conflict("模型配置已变更，请重新发起请求");
        return target.assessment() || "evaluation".equals(call.getCaller())
                ? bound.client().forAssessment() : bound.client();
    }

    public Reply embed(Call call) {
        return channel.serve(call, "model.embed", CALLERS, Embedding.class, request -> {
            var usage = new Receipt(request.target());
            var model = local(call, request.target(), ModelProfile.Kind.EMBEDDING).observed(usage);
            try {
                var vectors = model.embedBatch(request.inputs());
                return new Result(vectors, null, usage.latest, null);
            } catch (RuntimeException ex) {
                return usage.failed(ex);
            }
        });
    }

    public Reply decide(Call call) {
        return channel.serve(call, "model.decide", CALLERS, Chat.class, request -> {
            if (!request.decision() || request.thinking()) throw Fault.invalid("模型决策模式不匹配");
            return infer(call, request, null);
        });
    }

    public void generate(Call call, StreamObserver<Reply> observer) {
        var last = channel.serve(call, "model.generate", CALLERS, Chat.class, request -> {
            var result = infer(call, request, frame -> observer.onNext(channel.success(frame)));
            return new Frame(null, null, result);
        });
        observer.onNext(last);
        observer.onCompleted();
    }

    private Result infer(Call call, Chat request, Consumer<Frame> stream) {
        var usage = new Receipt(request.target());
        var model = local(call, request.target(), ModelProfile.Kind.CHAT).observed(usage);
        var profile = request.target().expected();
        if (!request.tools().isEmpty() && (!request.decision() || !profile.tools()))
            throw Fault.invalid("所选模型未声明工具能力");
        if (request.thinking()) {
            if (!profile.thinking() || stream == null) throw Fault.invalid("模型思考模式不匹配");
            model = model.withThinking(part -> stream.accept(new Frame(null, part, null)));
        }
        var messages = request.messages().stream().map(Turn::message).toList();
        var declarations = request.tools().stream().map(Schema::declaration).toList();
        try {
            if (request.decision()) {
                var reply = model.decide(messages, declarations);
                return new Result(null, Turn.from(reply), usage.latest, null);
            }
            model.stream(messages, part -> stream.accept(new Frame(part, null, null)));
            return new Result(null, null, usage.latest, null);
        } catch (RuntimeException ex) {
            return usage.failed(ex);
        }
    }

    // The caller's InferenceMeter remains the single settlement point, including partial failures.
    private final class Receipt implements MeasuredCall.AttemptReceipt {
        private final Target target;
        private volatile Usage latest;
        private volatile boolean refused;

        Receipt(Target target) { this.target = target; }

        @Override public void notSent() { refused = true; }

        @Override
        public void accept(Integer input, Integer output) {
            if (input != null && output != null && input > 0 && output >= 0
                    && (long) input + output < 100_000_000) latest = new Usage(input, output);
        }

        Result failed(RuntimeException ex) {
            String proof = null;
            if (refused && latest == null && target.ticket() != null) {
                var profile = target.expected();
                var claim = new BillingPort.Refusal(target.ticket(), target.subject().project(),
                        profile.provider() + "/" + profile.model());
                proof = Base64.getEncoder().encodeToString(channel.request("model.notSent", claim).toByteArray());
            }
            return new Result(null, null, latest, Problem.from(ex), proof);
        }
    }
}
