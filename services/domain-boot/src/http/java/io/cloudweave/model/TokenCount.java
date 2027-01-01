package io.cloudweave.model;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.*;


import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;

import java.util.*;

/** Local tokenizer. Counting a draft never incurs an RPC or writes a usage row. */
public final class TokenCount {
    private TokenCount() {}
    private static final Encoding CODEC =
            Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
    public static int count(String text) {
        return text == null ? 0 : CODEC.countTokensOrdinary(text);
    }

    public static int decisionTokens(AssistantMessage reply) {
        int n = count(reply.getText());
        for (var call : reply.getToolCalls()) n += count(call.name()) + count(call.arguments());
        return n;
    }

    public static int estimate(List<Message> messages, List<ToolCallback> tools) {
        int tokens = 3;
        for (var m : messages) {
            tokens += 4 + count(m.getText());
            if (m instanceof AssistantMessage am) {
                tokens += count(ContinuationCodec.continuation(am));
                for (var c : am.getToolCalls()) tokens += count(c.toString()) + 4;
            }
            if (m instanceof ToolResponseMessage tm)
                for (var t : tm.getResponses())
                    tokens += count(t.responseData()) + count(t.name()) + 4;
        }
        for (var tool : tools) {
            var d = tool.getToolDefinition();
            tokens += count(d.name()) + count(d.description()) + count(d.inputSchema()) + 12;
        }
        return tokens;
    }

}
