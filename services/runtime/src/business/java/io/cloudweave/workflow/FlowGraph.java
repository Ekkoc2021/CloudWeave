package io.cloudweave.workflow;

import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;

import static io.cloudweave.workflow.FlowDefinition.*;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;

import io.cloudweave.common.Fault;

import org.springframework.stereotype.Component;
import org.springframework.util.ConcurrentLruCache;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Alibaba Graph owns the edges. Callbacks only compute transitions so JDBC stays on the transaction
 * thread.
 */
@Component
public class FlowGraph {
    private static boolean routes(FlowDefinition.Node node, String value) {
        return switch (node.test()) {
            case CONTAINS -> value.contains(node.operand());
            case EQUALS -> value.equals(node.operand());
            case PREFIX -> value.startsWith(node.operand());
        };
    }

    private static final String FRAME = "cw.flow.frame";
    private final ConcurrentLruCache<FlowDefinition, CompiledGraph> cache =
            new ConcurrentLruCache<>(64, this::compile);

    public record Point(
            String node,
            String kind,
            String branch,
            String content,
            String reviewer,
            String note) {}

    public record Transition(List<Point> points, String cursor, String status, String input) {}

    public void validate(FlowDefinition def) {
        cache.get(def);
    }

    public Transition advance(
            FlowDefinition def,
            UUID id,
            String cursor,
            String input,
            List<Point> saved,
            List<String> completed) {
        var frame = new Frame(cursor, input, saved, completed);
        var cfg =
                RunnableConfig.builder().threadId(id.toString()).addMetadata(FRAME, frame).build();
        try {
            cache.get(def).invoke(Map.of("path", cursor), cfg).orElseThrow();
        } catch (RuntimeException ex) {
            for (Throwable cause = ex; cause != null; cause = cause.getCause())
                if (cause instanceof Fault f) throw f;
            throw ex;
        }
        return new Transition(List.copyOf(frame.points), frame.cursor, frame.status, frame.pending);
    }

    private CompiledGraph compile(FlowDefinition def) {
        try {
            var graph =
                    new StateGraph("workflow", KeyStrategy.builder().addStrategy("path").build());
            graph.addNode(
                    "entry",
                    (AsyncNodeActionWithConfig)
                            (state, config) ->
                                    CompletableFuture.completedFuture(
                                            Map.of("path", state.value("path").orElseThrow())));
            graph.addEdge(StateGraph.START, "entry");
            Map<String, String> starts = new LinkedHashMap<>();
            for (var node : def.nodes()) {
                starts.put(node.id(), node.id());
                graph.addNode(
                        node.id(),
                        (AsyncNodeActionWithConfig)
                                (state, config) -> {
                                    Frame frame = (Frame) config.metadata(FRAME).orElseThrow();
                                    return CompletableFuture.completedFuture(
                                            Map.of("path", frame.visit(node)));
                                });
            }
            graph.addConditionalEdges("entry", edge_async(s -> s.value("path", "")), starts);
            for (var node : def.nodes()) {
                Map<String, String> outlets = new LinkedHashMap<>();
                outlets.put("stop", StateGraph.END);
                outlets.put("next", destination(node.next()));
                if (node.kind() == Kind.ROUTE) outlets.put("match", destination(node.match()));
                graph.addConditionalEdges(node.id(), edge_async(s -> s.value("path", "")), outlets);
            }
            return graph.compile(CompileConfig.builder().saverConfig(new SaverConfig()).build());
        } catch (GraphStateException e) {
            throw Fault.invalid("工作流 Graph 编译失败，请检查节点和连线");
        }
    }

    private static String destination(String key) {
        return END.equals(key) ? StateGraph.END : key;
    }

    static String merge(Node n, List<String> answers) {
        if (n.kind() == Kind.AGENT) return answers.getFirst();
        return switch (n.merge()) {
            case LINES -> String.join("\n", answers);
            case UNIQUE -> String.join("\n", new LinkedHashSet<>(answers));
            case NUMBERED -> {
                var b = new StringJoiner("\n");
                for (int i = 0; i < answers.size(); i++)
                    b.add("[" + (i + 1) + " · " + n.jobs().get(i).agent() + "] " + answers.get(i));
                yield b.toString();
            }
        };
    }

    static String bounded(String value) {
        if (value == null || value.isBlank() || value.length() > 16000)
            throw new Fault(422, "FLOW_SIZE", "工作流节点的完整输入或输出须为 1 至 16000 字符");
        return value;
    }

    private static class Frame {
        final Map<String, String> values = new HashMap<>();
        final List<Point> points = new ArrayList<>();
        List<String> completed;
        String cursor, status = "COMPLETED", pending;

        Frame(String cursor, String input, List<Point> saved, List<String> completed) {
            this.cursor = cursor;
            this.completed = completed;
            values.put("input", input);
            values.put("last", input);
            saved.forEach(
                    p -> {
                        values.put(p.node(), p.content());
                        values.put("last", p.content());
                    });
        }

        String visit(Node node) {
            if (!node.id().equals(cursor)) throw Fault.conflict("检查点和 Graph 节点不一致");
            String value = bounded(values.get(node.input()));
            boolean match = false;
            switch (node.kind()) {
                case AGENT, PARALLEL -> {
                    if (completed.isEmpty()) {
                        status = "RUNNING";
                        pending = value;
                        return "stop";
                    }
                    if (completed.size() != node.jobs().size()) throw Fault.conflict("并行分支未齐");
                    value = bounded(merge(node, completed));
                    completed = List.of();
                }
                case APPROVAL, CHECKPOINT -> {
                    status = node.kind() == Kind.APPROVAL ? "APPROVAL" : "PAUSED";
                    pending = value;
                    return "stop";
                }
                case FORMAT -> value = bounded(node.text().replace("{value}", value));
                case ROUTE -> match = routes(node, value);
            }
            cursor = match ? node.match() : node.next();
            points.add(new Point(node.id(), node.kind().name(), cursor, value, null, null));
            values.put(node.id(), value);
            values.put("last", value);
            return match ? "match" : "next";
        }
    }
}
