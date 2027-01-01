package io.cloudweave.model;

import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;

/** Opaque request-local state carried only between Runtime and the signed Model endpoint. */
final class ContinuationCodec {
    private ContinuationCodec() {}
    private static final String STATE = "cw.provider.continuation";

    // Only kept in the model conversation of this run, never part of the final answer.
    private record Continuation(String text) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    public static String continuation(AssistantMessage m) {
        return m.getMetadata().get(STATE) instanceof Continuation value ? value.text() : "";
    }

    /** Recreate only the private provider state after a trusted model RPC. */
    static Map<String, Object> continuationState(String text) {
        return Map.of(STATE, new Continuation(text));
    }
}
