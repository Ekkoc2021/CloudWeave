package io.cloudweave.runtime;

import static io.cloudweave.catalog.ApiOutput.Delivery.*;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.cloudweave.catalog.ApiOutput;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;

import org.springframework.stereotype.Component;

import java.util.*;

/** The projection is applied before both inline replay and live SSE encoding. */
@Component
record RunOutput(RunStore store, ReasoningWindow window, Json json) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Result(
            Run run,
            ApiOutput.View apiOutput,
            List<ObjectNode> reasoning,
            List<ObjectNode> steps,
            Boolean reasoningIncomplete) {}

    Result result(Actor actor, UUID id) {
        var run = store.require(actor, id);
        return aggregate(actor, run, store.output(actor, run), false);
    }

    private Result aggregate(Actor actor, Run run, ApiOutput.View view, boolean terminalFrame) {
        if (!run.terminal()) return new Result(run, view, null, null, null);
        boolean notes = view.reasoningEnabled() && (!terminalFrame || view.reasoning() == FINAL);
        boolean process = view.stepsEnabled() && (!terminalFrame || view.steps() == FINAL);
        var reasoning = new ArrayList<ObjectNode>();
        var steps = new ArrayList<ObjectNode>();
        boolean incomplete = false;
        var events = store.summaryEvents(run.runId(), notes, process);
        long deadline = window.deadline();
        for (var event : events) {
            if (ReasoningWindow.KIND.equals(event.kind())) {
                var piece = json.read(window.hydrate(run.runId(), event, deadline).data(), ObjectNode.class);
                incomplete |= !piece.hasNonNull("text") || piece.path("truncated").asBoolean();
                piece.remove("part");
                reasoning.add(piece);
            } else {
                steps.add(json.read(event.data(), ObjectNode.class));
            }
        }
        if (notes || process) store.require(actor, run.runId());
        return new Result(
                run,
                view,
                notes ? reasoning : null,
                process ? steps : null,
                notes ? incomplete : null);
    }

    static boolean visible(ApiOutput.View view, String type) {
        return switch (type) {
            case "reasoning.delta" -> view.reasoning() == STREAM;
            case "answer.delta", "citation.added" -> view.answer() == STREAM;
            case "run.queued", "run.started", "run.cancelled", "run.failed", "run.completed" ->
                    true;
            default -> view.steps() == STREAM;
        };
    }

    RunStore.Page page(Actor actor, UUID id, int cursor, boolean invoke) {
        var page = store.page(actor, id, cursor);
        var view = page.output();
        boolean bundle =
                invoke
                        || view.reasoning() == FINAL
                        || view.steps() == FINAL
                        || view.answer() == FINAL;
        var events = page.events();
        for (int index = 0; index < events.size(); index++) {
            var event = events.get(index);
            // Keep the original durable cursor without disclosing which channel was suppressed.
            if (!visible(view, event.kind())) {
                events.set(
                        index,
                        new Run.Event(
                                event.seq(),
                                "cursor",
                                json.write(
                                        Map.of(
                                                "seq",
                                                event.seq(),
                                                "type",
                                                "cursor",
                                                "runId",
                                                id))));
            } else if ("run.started".equals(event.kind()) && view.steps() != STREAM) {
                var body = json.read(event.data(), ObjectNode.class);
                body.set("apiOutput", json.mapper().valueToTree(view));
                events.set(index, new Run.Event(event.seq(), event.kind(), json.write(body)));
            } else if (bundle && isTerminal(event.kind())) {
                var body = json.read(event.data(), ObjectNode.class);
                var run = store.require(actor, id);
                body.set("result", json.mapper().valueToTree(aggregate(actor, run, view, true)));
                events.set(index, new Run.Event(event.seq(), event.kind(), json.write(body)));
            }
        }
        return page;
    }

    private static boolean isTerminal(String kind) {
        return kind.equals("run.completed")
                || kind.equals("run.cancelled")
                || kind.equals("run.failed");
    }
}
