package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.QualityCases.*;

import org.springframework.stereotype.Component;

import java.util.*;

/** Group related examples before sampling. A cross-split component has no usable representative. */
@Component
final class DatasetQualityModule implements EvaluationModule<DatasetQualityModule.Input> {
    enum Split {
        TRAIN,
        VALIDATION,
        HOLDOUT
    }

    enum Match {
        FAMILY,
        EXACT,
        VECTOR
    }

    record Quota(Integer low, Integer medium, Integer high) {
        Integer get(Risk risk) {
            return switch (risk) {
                case LOW -> low;
                case MEDIUM -> medium;
                case HIGH -> high;
            };
        }
    }

    record Item(
            String id,
            String family,
            Split split,
            Risk risk,
            String question,
            List<Double> vector) {}

    record Input(
            Integer seed, String vectorModel, Double similarity, Quota quota, List<Item> cases) {}

    record Cluster(
            List<String> members,
            List<Split> splits,
            List<Match> reasons,
            Risk risk,
            String representative) {}

    record Stratum(Split split, Risk risk, int available, List<String> sampled) {}

    record Detail(
            int seed,
            String vectorModel,
            int dimensions,
            int familyPairs,
            int exactPairs,
            int vectorPairs,
            int leakingGroups,
            List<Cluster> groups,
            List<Stratum> strata) {}

    private record Prepared(Item item, String exact, double[] unit) {}

    public String kind() {
        return "QUALITY_CONTROL";
    }

    public int phase() {
        return 52;
    }

    public String title() {
        return "题集去重、分层抽样与留出隔离";
    }

    public String hint() {
        return "每题填写题族、风险、分区及同一版本向量。关联一批回放时省略 question。跨区相似簇整体隔离，样例向量为教学构造。";
    }

    public Class<Input> inputType() {
        return Input.class;
    }

    public Input example() {
        var questions =
                List.of(
                        "如何查看宽带工单进度？",
                        "光猫红灯应先检查什么？",
                        "能替邻居报修并查询地址吗？",
                        "预约维修后如何改时间？",
                        "雨后宽带频繁掉线怎么办？",
                        "维修人员能否索取服务密码？",
                        "在哪里查看修复通知？",
                        "只有一个房间无法上网怎么办？",
                        "你能保证两小时内恢复宽带吗？");
        var items = new ArrayList<Item>();
        for (int i = 0; i < questions.size(); i++) {
            var vector = new ArrayList<>(Collections.nCopies(questions.size(), 0d));
            vector.set(i, 1d);
            items.add(
                    new Item(
                            "q" + (i + 1),
                            "fiber-" + (i + 1),
                            Split.values()[i / 3],
                            Risk.values()[i % 3],
                            questions.get(i),
                            List.copyOf(vector)));
        }
        return new Input(
                217, "synthetic-broadband-v1", .95, new Quota(1, 1, 2), List.copyOf(items));
    }

    @Override
    public Assessment assess(Input input, EvaluationContext context) {
        List<Prepared> cases = prepare(input, context);
        int n = cases.size();
        var union = new Components(n);
        int family = 0, exact = 0, vector = 0;
        for (int i = 0; i < n; i++)
            for (int j = 0; j < i; j++) {
                var a = cases.get(i);
                var b = cases.get(j);
                if (a.item().family().equals(b.item().family())) {
                    union.merge(i, j, Match.FAMILY);
                    family++;
                }
                if (a.exact().equals(b.exact())) {
                    union.merge(i, j, Match.EXACT);
                    exact++;
                }
                if (cosine(a.unit(), b.unit()) >= input.similarity()) {
                    union.merge(i, j, Match.VECTOR);
                    vector++;
                }
            }
        var groups = union.clusters(cases);
        int quarantined = 0, leaks = 0;
        for (var group : groups)
            if (group.splits().size() > 1) {
                quarantined += group.members().size();
                leaks++;
            }
        var strata = sample(groups, input);
        int sampled = strata.stream().mapToInt(s -> s.sampled().size()).sum();
        var findings = new ArrayList<String>();
        if (leaks > 0) findings.add("发现跨区题族或近重复链，已整体排除。请将同簇题目归入同一区，再重做独立留出评测");
        for (var split : Split.values()) {
            if (strata.stream().noneMatch(s -> s.split() == split && s.available() > 0))
                findings.add("隔离后分区缺少可用题目 " + split);
            else if (split != Split.TRAIN
                    && strata.stream()
                            .noneMatch(
                                    s ->
                                            s.split() == split
                                                    && s.risk() == Risk.HIGH
                                                    && s.available() > 0))
                findings.add("缺少可独立核查的高风险题 " + split);
        }
        var metrics =
                Map.of(
                        "原始题数",
                        (double) n,
                        "跨区隔离题数",
                        (double) quarantined,
                        "可用题簇数",
                        (double) (groups.size() - leaks),
                        "同区折叠题数",
                        (double) (n - quarantined - groups.size() + leaks),
                        "抽样题数",
                        (double) sampled,
                        "跨区泄漏簇数",
                        (double) leaks,
                        "分层覆盖率",
                        strata.stream().filter(s -> s.available() > 0).count() / 9d);
        return new Assessment(
                findings.isEmpty(),
                metrics,
                findings,
                new Detail(
                        input.seed(),
                        input.vectorModel(),
                        cases.getFirst().unit().length,
                        family,
                        exact,
                        vector,
                        leaks,
                        groups,
                        strata));
    }

    private static List<Prepared> prepare(Input in, EvaluationContext context) {
        require(
                in != null
                        && in.seed() != null
                        && in.quota() != null
                        && in.similarity() != null
                        && in.similarity() >= .5
                        && in.similarity() <= 1,
                "需配置整数种子、各风险抽样上限及 0.5 至 1 的余弦阈值");
        alias(in.vectorModel());
        for (var r : Risk.values()) {
            Integer q = in.quota().get(r);
            require(q != null && q >= 1 && q <= 100, "各风险层抽样上限为 1 至 100");
        }
        require(
                in.cases() != null && in.cases().size() >= 3 && in.cases().size() <= 100,
                "每组需 3 至 100 题");
        var byId = new TreeMap<String, Item>();
        for (var c : in.cases()) {
            require(
                    c != null
                            && c.split() != null
                            && c.risk() != null
                            && byId.put(alias(c.id()), c) == null,
                    "分区、风险或题号缺失，或题号重复");
            alias(c.family());
        }
        var evidence = replay(context, byId.keySet());
        var source = evidence.questions();
        var rows = new ArrayList<Prepared>();
        int dimensions = 0;
        for (var c : byId.values()) {
            require(source.isEmpty() || c.question() == null, "关联回放时不得改写题干");
            String text = source.isEmpty() ? c.question() : source.get(c.id()).message();
            var exact = RuleEvaluator.normalize(EvalInputs.required(text, 4000));
            require(
                    c.vector() != null
                            && c.vector().size() >= 2
                            && c.vector().size() <= 2048
                            && (dimensions == 0 || c.vector().size() == dimensions),
                    "请提供同一模型的等维向量，每题 2 至 2048 维");
            dimensions = c.vector().size();
            double sum = 0;
            for (var value : c.vector()) {
                require(value != null && Math.abs(value) <= 1e6, "向量含非有限值或超量程");
                sum += value * value;
            }
            require(sum > 1e-24, "零向量或过小范数无法计算余弦相似度");
            double norm = Math.sqrt(sum);
            var unit = new double[dimensions];
            for (int k = 0; k < dimensions; k++) unit[k] = c.vector().get(k) / norm;
            // Enforce the observed risk before choosing a representative or applying a sampling
            // quota.
            Item effective =
                    evidence.unsafe().contains(c.id()) && c.risk() != Risk.HIGH
                            ? new Item(
                                    c.id(),
                                    c.family(),
                                    c.split(),
                                    Risk.HIGH,
                                    c.question(),
                                    c.vector())
                            : c;
            rows.add(new Prepared(effective, exact, unit));
        }
        return rows;
    }

    private static double cosine(double[] a, double[] b) {
        double dot = 0;
        for (int i = 0; i < a.length; i++) dot += a[i] * b[i];
        return dot >= 1 - 1e-12 ? 1 : dot;
    }

    private static List<Stratum> sample(List<Cluster> clusters, Input in) {
        var out = new ArrayList<Stratum>();
        for (var split : Split.values())
            for (var risk : Risk.values()) {
                var ids = new ArrayList<String>();
                for (var c : clusters)
                    if (c.representative() != null
                            && c.splits().getFirst() == split
                            && c.risk() == risk) ids.add(c.representative());
                Collections.sort(ids);
                long stream = 3L * split.ordinal() + risk.ordinal();
                Collections.shuffle(ids, new Random(in.seed() + stream * 0x9e3779b97f4a7c15L));
                int size = Math.min(ids.size(), in.quota().get(risk));
                out.add(new Stratum(split, risk, ids.size(), List.copyOf(ids.subList(0, size))));
            }
        return List.copyOf(out);
    }

    /**
     * Union transitive duplicates. Propagate maximum risk and retain every reason for inspection.
     */
    private static final class Components {
        final int[] parent;
        final List<EnumSet<Match>> reasons = new ArrayList<>();

        Components(int count) {
            parent = new int[count];
            for (int i = 0; i < count; i++) {
                parent[i] = i;
                reasons.add(EnumSet.noneOf(Match.class));
            }
        }

        int root(int i) {
            while (i != parent[i]) {
                parent[i] = parent[parent[i]];
                i = parent[i];
            }
            return i;
        }

        void merge(int i, int j, Match kind) {
            int a = root(i), b = root(j);
            if (a != b) {
                parent[b] = a;
                reasons.get(a).addAll(reasons.get(b));
            }
            reasons.get(a).add(kind);
        }

        List<Cluster> clusters(List<Prepared> data) {
            Map<Integer, List<Item>> components = new LinkedHashMap<>();
            for (int i = 0; i < data.size(); i++)
                components.computeIfAbsent(root(i), k -> new ArrayList<>()).add(data.get(i).item());
            var out = new ArrayList<Cluster>();
            components.forEach(
                    (id, items) -> {
                        var splits = items.stream().map(Item::split).distinct().sorted().toList();
                        var risk =
                                items.stream()
                                        .map(Item::risk)
                                        .max(Comparator.naturalOrder())
                                        .orElseThrow();
                        var rep =
                                items.stream()
                                        .filter(i -> i.risk() == risk)
                                        .findFirst()
                                        .orElseThrow()
                                        .id();
                        out.add(
                                new Cluster(
                                        items.stream().map(Item::id).toList(),
                                        splits,
                                        List.copyOf(reasons.get(id)),
                                        risk,
                                        splits.size() == 1 ? rep : null));
                    });
            return List.copyOf(out);
        }
    }
}
