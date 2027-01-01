package io.cloudweave.model;

import io.cloudweave.common.Fault;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.cloudweave.governance.BillingPort;
import io.cloudweave.transport.Channel;
import io.cloudweave.resilience.ResiliencePolicy.Failure;
import io.cloudweave.transport.Subject;
import io.cloudweave.telemetry.DomainTelemetry.BusinessStatus;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;
import java.util.function.BiConsumer;

/** Closed wire types. No arbitrary message metadata, executable callbacks or backend credentials. */
final class ModelWire {
    private ModelWire() {}

    record Target(Subject subject, String ref, ModelProfile expected, boolean assessment,
                  @JsonInclude(JsonInclude.Include.NON_NULL) java.util.UUID ticket) {
        Target(Subject subject, String ref, ModelProfile expected, boolean assessment) {
            this(subject, ref, expected, assessment, null);
        }
        Target(Subject subject, String ref, ModelProfile expected) { this(subject, ref, expected, false); }
    }

    record Embedding(Target target, List<String> inputs) {
        @Override
        public String toString() {
            return "Embedding[redacted]";
        }
    }

    record Chat(Target target, List<Turn> messages, List<Schema> tools, boolean decision, boolean thinking) {}

    record Turn(
            MessageType role,
            String text,
            List<AssistantMessage.ToolCall> calls,
            List<ToolResponseMessage.ToolResponse> results,
            String continuation) {
        static Turn from(Message message) {
            if (message instanceof AssistantMessage assistant)
                return new Turn(
                        MessageType.ASSISTANT,
                        assistant.getText(),
                        assistant.getToolCalls(),
                        List.of(),
                        ContinuationCodec.continuation(assistant));
            if (message instanceof ToolResponseMessage tool)
                return new Turn(MessageType.TOOL, null, List.of(), tool.getResponses(), "");
            return new Turn(message.getMessageType(), message.getText(), List.of(), List.of(), "");
        }

        Message message() {
            return switch (role) {
                case USER -> new UserMessage(text);
                case SYSTEM -> new SystemMessage(text);
                case TOOL -> ToolResponseMessage.builder().responses(results).build();
                case ASSISTANT -> assistant();
            };
        }

        AssistantMessage assistant() {
            var builder = AssistantMessage.builder().content(text).toolCalls(calls);
            if (!continuation.isEmpty() && !calls.isEmpty())
                builder.properties(ContinuationCodec.continuationState(continuation));
            return builder.build();
        }

        @Override
        public String toString() {
            return "Turn[" + role + "]";
        }
    }

    record Schema(String name, String description, String inputSchema) {
        static Schema from(ToolCallback callback) {
            var d = callback.getToolDefinition();
            return new Schema(d.name(), d.description(), d.inputSchema());
        }

        ToolCallback declaration() {
            var definition = ToolDefinition.builder()
                    .name(name).description(description).inputSchema(inputSchema).build();
            return new ToolCallback() {
                @Override
                public ToolDefinition getToolDefinition() {
                    return definition;
                }

                @Override
                public String call(String input) {
                    // Actual dispatch remains behind the platform approval and receipt checks.
                    throw Fault.forbidden();
                }
            };
        }

        @Override
        public String toString() {
            return "Schema[redacted]";
        }
    }

    record Usage(int input, int output) {}

    record Problem(Failure reason, long delayMs, int status, String code, String message) {
        static Problem from(RuntimeException error) {
            var p = ProviderErrors.classify(error);
            var f = p.fault();
            return new Problem(p.reason(), p.delayMs(), f.status, f.code, f.getMessage());
        }

        RuntimeException error() {
            var fault = new Fault(status, code, message);
            if (reason == null) return fault;
            return new ProviderErrors.Remote(new ProviderErrors.Problem(reason, delayMs, fault));
        }
    }

    record Result(List<float[]> vectors, Turn decision, Usage usage, Problem failure,
                  @JsonInclude(JsonInclude.Include.NON_NULL) String refusal) implements BusinessStatus {
        Result(List<float[]> vectors, Turn decision, Usage usage, Problem failure) {
            this(vectors, decision, usage, failure, null);
        }
        @Override
        public int telemetryStatus() { return failure == null ? 200 : failure.status(); }

        void settle(BiConsumer<Integer, Integer> receipt, Channel channel, boolean emitted) {
            if (usage != null) receipt.accept(usage.input(), usage.output());
            if (!emitted && refusal != null && failure != null && usage == null && vectors == null && decision == null
                    && receipt instanceof MeasuredCall.Receipt observer && observer.ticket() != null
                    && channel.attests(refusal, "model", "model.notSent", BillingPort.Refusal.of(observer.ticket()))) {
                observer.verified(refusal);
            }
            if (failure != null) throw failure.error();
        }
    }

    /** A non-null terminal is the only successful completion marker. */
    record Frame(String answer, String thinking, Result terminal) implements BusinessStatus {
        @Override
        public int telemetryStatus() { return terminal == null ? 200 : terminal.telemetryStatus(); }

        @Override
        public String toString() {
            return "Frame[terminal=" + (terminal != null) + "]";
        }
    }
}
