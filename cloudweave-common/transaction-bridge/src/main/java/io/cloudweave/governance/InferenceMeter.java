package io.cloudweave.governance;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.model.*;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.*;

@Service
public class InferenceMeter {
    private static final Encoding CODEC =
            Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
    private final Ledger ledger;

    public InferenceMeter(Ledger ledger) {
        this.ledger = ledger;
    }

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
                tokens += count(ThinkingChat.continuation(am));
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

    public Ledger.Reservation book(
            Actor a, UUID run, String origin, ModelProfile p, int input, Ledger.Reservation prior) {
        return ledger.reserve(
                new Ledger.Request(
                        a.project(),
                        run,
                        origin,
                        p.provider() + "/" + p.model(),
                        input,
                        p.maxTokens() == null ? 0 : p.maxTokens()),
                prior);
    }

    public static Fault rejection(Ledger.Reservation r) {
        if ("PRICE_MISSING".equals(r.denial())) return new Fault(409, "PRICE_MISSING", "未配置模型费率");
        return new Fault(429, r.denial(), "调用超过项目分钟或当日预算");
    }

    public <T> T call(Ledger.Reservation ticket, ModelPort client, Function<ModelPort, T> action) {
        return measure(ticket, receipt -> action.apply(client.observed(receipt)));
    }

    public <T> T rank(
            Actor a,
            UUID run,
            String model,
            String query,
            List<String> docs,
            Supplier<T> action,
            ToIntFunction<T> tokens) {
        int input = docs.stream().mapToInt(x -> count(x) + count(query) + 4).sum();
        var ticket =
                ledger.reserve(
                        new Ledger.Request(a.project(), run, "RERANK", model, input, 0), null);
        return measure(
                ticket,
                receipt -> {
                    T result = action.get();
                    receipt.accept(tokens.applyAsInt(result), 0);
                    return result;
                });
    }

    public float[] embed(Actor a, UUID run, String origin, ModelDirectory.Target t, String input) {
        return call(
                book(a, run, origin, t.profile(), count(input), null),
                t.client(),
                c -> c.embed(input));
    }

    public List<float[]> embedBatch(
            Actor actor, UUID run, String origin, ModelDirectory.Target t, List<String> texts) {
        int tokens = texts.stream().mapToInt(InferenceMeter::count).sum();
        return call(
                book(actor, run, origin, t.profile(), tokens, null),
                t.client(),
                c -> c.embedBatch(texts));
    }

    private <T> T measure(Ledger.Reservation ticket, Function<Receipt, T> action) {
        if (ticket.denial() != null) throw rejection(ticket);
        long start = System.nanoTime();
        Receipt receipt = new Receipt();
        boolean ok = false;
        try {
            T result = action.apply(receipt);
            ok = true;
            return result;
        } finally {
            // On cancellation release the JDBC thread from interruption only for reconciliation.
            boolean interrupted = Thread.interrupted();
            try {
                var totals = receipt.totals;
                ledger.settle(
                        ticket,
                        totals == null ? ticket.request().input() : totals[0],
                        totals == null ? ticket.request().output() : totals[1],
                        totals != null,
                        ok,
                        (System.nanoTime() - start) / 1000000);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    static class Receipt implements BiConsumer<Integer, Integer> {
        private volatile int[] totals;

        public void accept(Integer in, Integer out) {
            if (in != null && out != null && in > 0 && out >= 0 && (long) in + out < 100000000)
                totals = new int[] {in, out};
        }
    }
}
