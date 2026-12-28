package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;

import java.util.*;
import java.util.regex.Pattern;

/** Bounded, declarative predicates over a server-computed report. Never executes user code. */
public final class EvalDecisions {
    private static final Pattern ID = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,31}");
    private static final int MAX_NODES = 24;
    private static final int MAX_DEPTH = 6;
    private static final int MAX_INPUTS = 6;

    public record Graph(String root, List<Node> nodes) {}

    public record Node(
            String id, String op, String metric, Double threshold, List<String> inputs) {}

    public record Step(String id, String op, String state, Double score, String reason) {}

    public record Outcome(String root, String state, List<Step> steps) {}

    private EvalDecisions() {}

    /** Return an immutable postorder, including each shared dependency exactly once. */
    public static Graph validate(Graph graph) {
        if (graph == null
                || !id(graph.root())
                || graph.nodes() == null
                || graph.nodes().isEmpty()
                || graph.nodes().size() > MAX_NODES) throw Fault.invalid("指定根节点和 1–24 个决策节点");
        var nodes = new HashMap<String, Node>();
        for (var node : graph.nodes()) {
            if (node == null || !id(node.id()) || nodes.containsKey(node.id()))
                throw Fault.invalid("节点标识须唯一，以字母开头，只含字母数字和 _-，最长 32 位");
            List<String> inputs = node.inputs() == null ? List.of() : node.inputs();
            if ("SCORE".equals(node.op())) {
                if (node.metric() == null
                        || !EvalInputs.METRICS.contains(node.metric())
                        || !ratio(node.threshold())
                        || node.threshold() == 0
                        || !inputs.isEmpty())
                    throw Fault.invalid("SCORE 仅允许已登记指标和 (0,1] 阈值，不允许子节点");
            } else if ("ALL".equals(node.op()) || "ANY".equals(node.op())) {
                if (node.metric() != null
                        || node.threshold() != null
                        || inputs.size() < 2
                        || inputs.size() > MAX_INPUTS
                        || inputs.stream().anyMatch(s -> !id(s))
                        || new HashSet<>(inputs).size() != inputs.size())
                    throw Fault.invalid("ALL / ANY 仅接受 2–6 个不同的子节点");
            } else throw Fault.invalid("决策节点只允许 SCORE、ALL、ANY");
            nodes.put(
                    node.id(),
                    new Node(
                            node.id(),
                            node.op(),
                            node.metric(),
                            node.threshold(),
                            List.copyOf(inputs)));
        }
        var order = new ArrayList<Node>();
        visit(graph.root(), nodes, new HashSet<>(), new HashMap<>(), order);
        if (order.size() != nodes.size()) throw Fault.invalid("决策图存在根节点无法引用的节点");
        return new Graph(graph.root(), List.copyOf(order));
    }

    static boolean ratio(Double n) {
        return n != null && n >= 0 && n <= 1;
    }

    private static boolean id(String text) {
        return text != null && ID.matcher(text).matches();
    }

    private static int visit(
            String id,
            Map<String, Node> nodes,
            Set<String> path,
            Map<String, Integer> heights,
            List<Node> order) {
        // Memoize height, not just visited: another parent can have a longer path to this subtree.
        if (heights.containsKey(id)) return heights.get(id);
        var node = nodes.get(id);
        if (node == null) throw Fault.invalid("决策图引用不存在的节点");
        if (!path.add(id)) throw Fault.invalid("决策图不能含环");
        int height = 1;
        for (var child : node.inputs())
            height = Math.max(height, 1 + visit(child, nodes, path, heights, order));
        path.remove(id);
        if (height > MAX_DEPTH) throw Fault.invalid("决策图最多 6 层，含根节点和指标节点");
        heights.put(id, height);
        order.add(node);
        return height;
    }

    public static Outcome evaluate(Graph graph, EvalReports.Report report) {
        return evaluateChecked(validate(graph), report);
    }

    static Outcome evaluateChecked(Graph validated, EvalReports.Report report) {
        var metrics = new HashMap<String, EvalReports.Health>();
        for (var metric : report.metrics()) metrics.put(metric.key(), metric);
        var steps = new LinkedHashMap<String, Step>();
        for (var node : validated.nodes()) {
            var step =
                    node.op().equals("SCORE")
                            ? leaf(node, metrics.get(node.metric()), report.total())
                            : combine(node, steps);
            steps.put(node.id(), step);
        }
        return new Outcome(
                validated.root(), steps.get(validated.root()).state(), List.copyOf(steps.values()));
    }

    private static Step leaf(Node node, EvalReports.Health metric, int total) {
        int measured = metric == null ? 0 : metric.measured();
        if (metric == null
                || !ratio(metric.score())
                || total <= 0
                || measured != total
                || "MISSING".equals(metric.status()))
            return new Step(
                    node.id(),
                    node.op(),
                    "MISSING",
                    null,
                    node.metric() + " 缺测，实测 " + measured + "/" + total);
        boolean pass = metric.score() + 1e-12 >= node.threshold();
        return new Step(
                node.id(),
                node.op(),
                pass ? "PASS" : "FAIL",
                metric.score(),
                node.metric() + (pass ? " 达到 " : " 低于 ") + node.threshold());
    }

    private static Step combine(Node node, Map<String, Step> steps) {
        var missing = new ArrayList<String>();
        var passed = new ArrayList<String>();
        var failed = new ArrayList<String>();
        for (String id : node.inputs()) {
            switch (steps.get(id).state()) {
                case "PASS" -> passed.add(id);
                case "FAIL" -> failed.add(id);
                default -> missing.add(id);
            }
        }
        // Missing evidence wins over both boolean operators, including ANY with a passing sibling.
        if (!missing.isEmpty())
            return new Step(
                    node.id(), node.op(), "MISSING", null, "待补证据 " + String.join("、", missing));
        boolean pass = node.op().equals("ALL") ? failed.isEmpty() : !passed.isEmpty();
        return new Step(
                node.id(),
                node.op(),
                pass ? "PASS" : "FAIL",
                null,
                (pass ? "满足 " : "未满足 ") + String.join("、", pass ? passed : failed));
    }
}
