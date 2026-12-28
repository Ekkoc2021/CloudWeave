package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.EvalModel.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/**
 * Explicit local experiment, excluded from Maven's default *Test pattern. Run from the repository
 * root with JDK 21: mvn -f server/pom.xml -Dtest=EvalBench "-DargLine=-Xms256m -Xmx256m
 * -XX:ActiveProcessorCount=2 -XX:+UseSerialGC" test Results stay under server/target until
 * deliberately reviewed and archived.
 */
public final class EvalBench {
    private static final int CASES = 64;
    private static final int BATCHES = 12;
    private static final int WARMUP = 12;
    private static final int ROUNDS = 24;
    private static final List<String> ORDERS = List.of("ABC", "BCA", "CAB", "CBA", "ACB", "BAC");
    private static final Policy POLICY =
            new Policy(
                    .8,
                    .95,
                    .05,
                    1000,
                    10_000_000,
                    List.of("execution", "abstention", "task", "mrr"));

    private final EvalEngine outcome = new EvalEngine(List.of(new OutcomeEvaluator()));
    private final EvalEngine multi = new EvalEngine();
    private final List<Example> cases = IntStream.range(0, CASES).mapToObj(Example::of).toList();
    private final List<Sample> baseline = grade(multi, true);
    // Publish every timed batch's result. The black hole retains at most one batch per arm.
    private volatile List<Sample> scores;
    private volatile EvalReports.Report report;
    private volatile EvalReports.Comparison comparison;

    private record Example(Question question, Trace baseline, Trace candidate) {
        static Example of(int i) {
            String tag = "RIVER-" + i;
            String expected = "QH-" + i;
            String forbidden = "OLD-" + i;
            String ticket = "WO-" + i;
            String answer = "适用 " + expected + "，当前状态待核实，沿用标签 " + tag;
            Question q =
                    new Question(
                            "q" + i,
                            "查工单 " + ticket + " 的升级规则与状态，带上上次的标签。",
                            Map.of("workOrderId", ticket),
                            List.of(expected),
                            List.of(forbidden),
                            List.of("current"),
                            List.of("load_skill", "lookup_ticket"),
                            List.of("support"),
                            List.of(tag),
                            false,
                            answer);
            boolean oldError = i % 8 == 3 || i % 8 == 4;
            boolean newError = i % 8 == 0;
            return new Example(q, trace(q, oldError), trace(q, newError));
        }

        private static Trace trace(Question q, boolean error) {
            String current = "青禾新规 " + q.expected().getFirst();
            String archived = "其他地区旧规 " + q.forbidden().getFirst();
            return new Trace(
                    q.id(),
                    error ? "适用 " + q.forbidden().getFirst() : q.reference(),
                    error ? List.of("archived", "current") : List.of("current", "archived"),
                    error ? List.of(archived, current) : List.of(current, archived),
                    error ? List.of("load_skill") : q.tools(),
                    error ? List.of("general") : q.skills(),
                    q.memories(),
                    false,
                    20,
                    100,
                    20_000,
                    "completed",
                    null);
        }
    }

    private List<Sample> grade(EvalEngine engine, boolean before) {
        var samples = new ArrayList<Sample>(CASES);
        for (var c : cases) {
            var t = before ? c.baseline : c.candidate;
            samples.add(new Sample(t, engine.evaluate(c.question, t)));
        }
        return samples;
    }

    private long elapsed(char arm) {
        var engine = arm == 'A' ? outcome : multi;
        long start = System.nanoTime();
        for (int i = 0; i < BATCHES; i++) {
            var batch = grade(engine, false);
            scores = batch;
            if (arm == 'C') {
                report = EvalReports.summarize(batch, POLICY);
                comparison = EvalReports.compare(baseline, batch, POLICY);
            }
        }
        return System.nanoTime() - start;
    }

    private record Round(String order, Map<String, Long> elapsedNs) {}

    private record Time(
            long medianBatchNs, long p95BatchNs, double medianUsPerCase, double p95UsPerCase) {}

    private List<Round> measure() {
        var results = new ArrayList<Round>();
        for (int r = 0; r < WARMUP + ROUNDS; r++) {
            String order = ORDERS.get(r % ORDERS.size());
            Map<String, Long> times = new TreeMap<>();
            for (char arm : order.toCharArray()) times.put(String.valueOf(arm), elapsed(arm));
            if (r >= WARMUP) results.add(new Round(order, times));
        }
        return results;
    }

    private static Time summarize(List<Round> rows, String arm) {
        long[] ns = rows.stream().mapToLong(row -> row.elapsedNs.get(arm)).sorted().toArray();
        long median = (ns[ns.length / 2 - 1] + ns[ns.length / 2]) / 2;
        long high = ns[(int) Math.ceil(.95 * ns.length) - 1];
        double scale = 1000d * BATCHES * CASES;
        return new Time(median / BATCHES, high / BATCHES, median / scale, high / scale);
    }

    private Map<String, Object> experiment() {
        var rows = measure();
        var task =
                comparison.deltas().stream()
                        .filter(d -> d.key().equals("task"))
                        .findFirst()
                        .orElseThrow();
        if (task.paired() != CASES
                || task.before() != .75
                || task.after() != .875
                || task.regressions().size() != 8
                || report.passed()
                || comparison.passed()
                || report.tasks().stream().noneMatch(t -> t.key().equals("safety")))
            throw new IllegalStateException("合成样本质量或安全门禁与控制条件不符，请检查评分实现");

        var result = new LinkedHashMap<String, Object>();
        result.put("synthetic", true);
        result.put("scope", "本机单线程 JVM，已准备好的合成对象，不含服务请求、模型、数据库和文件读写。");
        result.put("java", System.getProperty("java.version"));
        result.put("os", System.getProperty("os.name"));
        result.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        result.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        result.put("cases", CASES);
        result.put("batchesPerArmPerRound", BATCHES);
        result.put("warmupRounds", WARMUP);
        result.put("policy", POLICY);
        result.put(
                "arms",
                new TreeMap<>(
                        Map.of(
                                "A", "结果规则",
                                "B", "结果规则与检索、工具、技能、记忆评测",
                                "C", "B 加候选报告及独立配对比较。基线预先评分，比较时重新检查候选门禁。")));
        result.put("control", task);
        result.put("passed", comparison.passed());
        result.put("distribution", "各轮记录总纳秒。单批与单题取轮均摊，再跨轮取中位和最近秩 P95。不可解读为单次请求尾延迟或服务容量。");
        result.put("rounds", rows);
        var summary = new TreeMap<String, Time>();
        for (var arm : List.of("A", "B", "C")) summary.put(arm, summarize(rows, arm));
        result.put("summary", summary);
        return result;
    }

    public static void main(String[] args) throws IOException {
        var output =
                new ObjectMapper()
                        .writerWithDefaultPrettyPrinter()
                        .writeValueAsString(new EvalBench().experiment());
        if (args.length == 0) System.out.println(output);
        else Files.writeString(Path.of(args[0]), output.replace("\r\n", "\n") + "\n");
    }

    @Test
    void runManually() throws IOException {
        main(new String[] {"target/32-benchmark.json"});
    }
}
