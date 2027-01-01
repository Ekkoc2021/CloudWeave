package io.cloudweave.model;

import static io.cloudweave.model.ModelWire.*;

import io.cloudweave.common.Fault;
import io.cloudweave.domain.v1.Call;
import io.cloudweave.domain.v1.Models;
import io.cloudweave.domain.v1.Reply;
import io.cloudweave.identity.Actor;
import io.cloudweave.resilience.ResiliencePolicy.Failure;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.Subject;

import org.apache.dubbo.common.stream.ClientCallStreamObserver;
import org.apache.dubbo.common.stream.ClientResponseObserver;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Per-attempt proxy. Keep approval, quota settlement and retry gates on the execution thread. */
public final class RemoteModel implements ModelPort {
    private final Models stub;
    private final Channel channel;
    private final Target target;
    private final Consumer<String> thinking;
    private final BiConsumer<Integer, Integer> receipt;

    private RemoteModel(
            Models stub, Channel channel, Target target, Consumer<String> thinking,
            BiConsumer<Integer, Integer> receipt) {
        this.stub = stub;
        this.channel = channel;
        this.target = target;
        this.thinking = thinking;
        this.receipt = receipt;
    }

    public static ModelPort create(
            Models stub, Channel channel, Actor actor, String ref, ModelProfile profile) {
        var target = new Target(Subject.of(actor), ref, profile);
        return new RemoteModel(stub, channel, target, null, (in, out) -> {});
    }

    @Override
    public ModelPort forAssessment() {
        var marked = new Target(target.subject(), target.ref(), target.expected(), true, target.ticket());
        return new RemoteModel(stub, channel, marked, thinking, receipt);
    }

    @Override
    public ModelPort withThinking(Consumer<String> observer) {
        return target.expected().thinking()
                ? new RemoteModel(stub, channel, target, observer, receipt) : this;
    }

    @Override
    public ModelPort observed(BiConsumer<Integer, Integer> usage) {
        var id = usage instanceof MeasuredCall.Receipt observer && observer.ticket() != null
                ? observer.ticket().id() : null;
        var observed = new Target(target.subject(), target.ref(), target.expected(), target.assessment(), id);
        return new RemoteModel(stub, channel, observed, thinking, usage);
    }

    @Override
    public String embeddingModel() {
        return target.expected().model();
    }

    @Override
    public float[] embed(String input) {
        return embedBatch(List.of(input)).getFirst();
    }

    @Override
    public List<float[]> embedBatch(List<String> inputs) {
        var call = channel.request("model.embed", new Embedding(target, inputs));
        var result = unary(() -> stub.embed(call));
        if (result.vectors() == null || result.vectors().size() != inputs.size()) throw protocol();
        return result.vectors();
    }

    @Override
    public AssistantMessage decide(List<Message> messages, List<ToolCallback> allowed) {
        var request = new Chat(target, messages.stream().map(Turn::from).toList(),
                allowed.stream().map(Schema::from).toList(), true, thinking != null);
        var result = thinking == null
                ? unary(() -> stub.decide(channel.request("model.decide", request)))
                : generate(request, ignored -> { throw protocol(); });
        if (result.decision() == null) throw protocol();
        return result.decision().assistant();
    }

    @Override
    public String stream(List<Message> messages, Consumer<String> delta) {
        var answer = new StringBuilder();
        var request = new Chat(target, messages.stream().map(Turn::from).toList(),
                List.of(), false, thinking != null);
        generate(request, part -> {
            answer.append(part);
            delta.accept(part);
        });
        return answer.toString();
    }

    private Result unary(Supplier<Reply> operation) {
        Reply reply;
        try {
            reply = operation.get();
        } catch (RpcException failure) {
            throw transport(failure);
        }
        var result = channel.read(reply, Result.class);
        result.settle(receipt, channel, false);
        return result;
    }

    private Result generate(Chat request, Consumer<String> answer) {
        var stream = new Inbox();
        try {
            stub.generate(channel.request("model.generate", request), stream);
            Result terminal = null;
            boolean emitted = false;
            for (Reply reply; (reply = stream.next()) != null; ) {
                if (terminal != null) throw protocol();
                var frame = channel.read(reply, Frame.class);
                if (frame.terminal() != null) {
                    terminal = frame.terminal();
                    terminal.settle(receipt, channel, emitted || frame.answer() != null || frame.thinking() != null);
                } else if (frame.answer() != null) {
                    emitted = true;
                    answer.accept(frame.answer());
                } else if (frame.thinking() != null && thinking != null) {
                    emitted = true;
                    thinking.accept(frame.thinking());
                } else throw protocol();
            }
            if (terminal == null) throw protocol();
            return terminal;
        } catch (RpcException failure) {
            throw transport(failure);
        } finally {
            stream.cancelPending();
        }
    }

    private static Fault protocol() {
        return new Fault(502, "MODEL_PROTOCOL", "模型服务返回的消息不完整");
    }

    private static RuntimeException transport(Throwable error) {
        Failure kind = error instanceof RpcException rpc && rpc.isTimeout()
                ? Failure.TIMEOUT : Failure.CONNECTION;
        var fault = new Fault(503, "MODEL_" + kind, "模型服务暂不可用");
        return new ProviderErrors.Remote(new ProviderErrors.Problem(kind, 0, fault));
    }

    /** Never block a Dubbo I/O callback on JDBC writes. Bound retained data for slow consumers. */
    private static final class Inbox implements ClientResponseObserver<Call, Reply> {
        private static final Reply END = Reply.getDefaultInstance();
        private final ArrayBlockingQueue<Reply> inbox = new ArrayBlockingQueue<>(128);
        private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(110);
        private volatile ClientCallStreamObserver<Call> call;
        private volatile RuntimeException failure;
        private volatile boolean closed;

        @Override
        public void beforeStart(ClientCallStreamObserver<Call> request) {
            this.call = request;
        }

        @Override
        public void onNext(Reply value) {
            if (!closed && !inbox.offer(value)) {
                failure = new Fault(503, "MODEL_BACKPRESSURE", "模型事件消费过慢");
                cancelPending();
            }
        }

        @Override
        public void onError(Throwable error) {
            if (!closed) {
                failure = transport(error);
                onCompleted();
            }
        }

        @Override
        public void onCompleted() {
            closed = true;
            inbox.offer(END);
        }

        Reply next() {
            try {
                var value = closed ? inbox.poll() : inbox.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (value != null && value != END) return value;
                if (failure != null) throw failure;
                if (!closed) throw transport(new RpcException(RpcException.TIMEOUT_EXCEPTION, "model stream"));
                return null;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new Fault(503, "MODEL_CANCELLED", "模型请求已取消");
            }
        }

        void cancelPending() {
            if (closed) return;
            closed = true;
            if (call != null) {
                try {
                    call.onError(new java.util.concurrent.CancellationException("model stream cancelled"));
                } catch (RuntimeException ignored) {
                    // Cancellation is best effort. Preserve the original callback or provider failure.
                }
            }
        }
    }
}
