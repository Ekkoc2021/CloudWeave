package io.cloudweave.evaluation;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.evaluation.SelectionModule.*;
import io.cloudweave.model.ModelProfile;

import java.util.*;
import java.util.regex.Pattern;

/** Verifies membership and snapshots before any ranking. Question positions refer to the suite. */
record SelectionExperiment(
        SelectionFactor factor,
        Policy policy,
        Fold development,
        Fold holdout,
        List<SelectionFactor.Change> changes,
        SelectionSnapshots.Data snapshots,
        long recordedCostNano) {
    record Fold(Suite suite, List<Detail> versions) {
        List<Sample> slice(int version, List<Integer> positions) {
            Map<String, Sample> byId = new HashMap<>();
            for (var s : versions.get(version).samples()) byId.put(s.trace().id(), s);
            return positions.stream()
                    .map(n -> byId.get(suite.questions().get(n - 1).id()))
                    .toList();
        }
    }

    private static final Pattern PIN = Pattern.compile("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}");
    private static final Pattern FAMILY = Pattern.compile("(?:\\.v37-(?:scene|steps|depth))+$");
    private static final Pattern PUNCTUATION = Pattern.compile("[\\p{P}\\p{Z}\\s]+");
    private static final Pattern SENTENCE = Pattern.compile("[\\p{IsHan}，、]{7,159}。");
    private static final Pattern TOPIC = Pattern.compile("修复|恢复|承诺|受理|工单|故障");

    static SelectionExperiment load(
            Input input, EvaluationContext context, SelectionSnapshots source) {
        context.actor().manage();
        int count = context.jobs().size();
        int n = count / 2;
        if (input == null
                || input.factor() == null
                || count < 4
                || count % 2 != 0
                || n > 12
                || input.maxRounds() < 1
                || input.maxRounds() > 11
                || n - 1 > input.maxRounds()
                || input.maxCostNano() < 1
                || !(input.minGain() >= 0 && input.minGain() <= 1))
            throw Fault.invalid("按相同顺序选择开发和留出批次，各 2–12 版。候选上限为 1–11，最低收益 0–1，复盘预算必须为正");
        var factor = input.checkedFactor();
        var sentences = sentences(input, n - 1);
        var a = fold(context, 0, n);
        var b = fold(context, n, count);
        split(a.suite(), b.suite());
        validateRoutes(input.routes(), a.suite().questions().size(), b.suite().questions().size());

        var first = a.versions().getFirst().job();
        Set<UUID> jobs = new HashSet<>(), runs = new HashSet<>();
        List<UUID> releases = new ArrayList<>();
        long spent = 0;
        for (int i = 0; i < n; i++) {
            for (var fold : List.of(a, b)) {
                var d = fold.versions().get(i);
                checkJob(d, first, fold.suite(), jobs, runs);
                long cost = d.report().costNano();
                if (cost < 0 || cost > Long.MAX_VALUE - spent) throw Fault.invalid("计费合计超出可核验范围");
                spent += cost;
            }
            Job dev = a.versions().get(i).job(), held = b.versions().get(i).job();
            AgentSpec spec = context.releases().get(dev.releaseId());
            if (!dev.agentKey().equals(held.agentKey())
                    || !dev.releaseId().equals(held.releaseId())
                    || releases.contains(dev.releaseId())
                    || spec == null
                    || !pinned(spec.modelRef())
                    || (factor == SelectionFactor.RERANK
                            && (!spec.grounded() || !pinned(spec.retrievalRef()))))
                throw Fault.invalid("按原版优先、两组同序选择独立发布版本。需固定模型，重排对照还需固定检索策略");
            releases.add(dev.releaseId());
        }
        var snapshots = source.read(context, releases, runs, factor == SelectionFactor.RERANK);
        List<SelectionFactor.Change> changes = new ArrayList<>();
        Set<Object> variants = new HashSet<>();
        for (int i = 0; i < n; i++) {
            AgentSpec actual = context.releases().get(releases.get(i));
            var model = snapshots.models().get(actual.modelRef());
            if (model == null || model.kind() != ModelProfile.Kind.CHAT)
                throw Fault.invalid("无法核验对话模型配置");
            if (i == 0) continue;
            boolean prompt = factor == SelectionFactor.PROMPT;
            var base = context.releases().get(releases.get(prompt ? i - 1 : 0));
            var change =
                    factor.verify(base, actual, snapshots, prompt ? sentences.get(i - 1) : null);
            Object identity =
                    switch (factor) {
                        case MODEL -> model.provider() + "/" + model.model();
                        case PROMPT -> i;
                        case TOOL -> actual.tools();
                        case SKILL ->
                                List.of(
                                        actual.skill(),
                                        Optional.ofNullable(actual.skillRef()),
                                        Optional.ofNullable(actual.studio()));
                        case MEMORY -> Optional.ofNullable(actual.memoryRef());
                        case RAG -> Optional.ofNullable(actual.knowledgeBase());
                        default -> change.after();
                    };
            if (!variants.add(identity)) throw Fault.invalid("相同变量取值不能作为独立候选重复比较");
            changes.add(change);
        }
        var policy = a.suite().policy();
        return new SelectionExperiment(
                factor,
                first.judgeKey() == null ? policy : policy.withJudge(),
                a,
                b,
                List.copyOf(changes),
                snapshots,
                spent);
    }

    private static boolean pinned(String ref) {
        return ref != null && PIN.matcher(ref).matches();
    }

    private static List<String> sentences(Input input, int rounds) {
        var items = input.approvedAdditions();
        if (input.checkedFactor() != SelectionFactor.PROMPT) {
            if (items != null && !items.isEmpty()) throw Fault.invalid("仅提示词试验允许填写核准句");
            return List.of();
        }
        if (items == null) items = List.of(SelectionFactor.PROMISE);
        if (input.maxRounds() > 4
                || rounds > 4
                || items.size() != rounds
                || new HashSet<>(items).size() != rounds)
            throw Fault.invalid("提示词每轮需要一个不同的已核准单句，最多四轮");
        for (var sentence : items) {
            if (sentence == null
                    || !SENTENCE.matcher(sentence).matches()
                    || !TOPIC.matcher(sentence).find())
                throw Fault.invalid("核准句须为 8–160 字中文故障受理单句，允许中文逗号与顿号，以句号结尾");
        }
        return items;
    }

    private static Fold fold(EvaluationContext c, int start, int end) {
        var details = c.jobs().subList(start, end);
        var id = details.getFirst().job().suiteId();
        var suite = c.suites().get(id);
        if (suite == null || !id.equals(suite.id())) throw Fault.invalid("缺少已授权题集快照");
        return new Fold(suite, List.copyOf(details));
    }

    private static void checkJob(Detail d, Job first, Suite suite, Set<UUID> jobs, Set<UUID> runs) {
        Job j = d.job();
        if (!j.live()
                || j.external() != null
                || !j.complete()
                || j.releaseId() == null
                || j.agentKey() == null
                || !jobs.add(j.id())
                || !suite.id().equals(j.suiteId())
                || j.done() != j.total()
                || d.report() == null
                || j.total() != d.report().total()
                || j.total() != d.samples().size()
                || j.total() != suite.questions().size()
                || !Objects.equals(j.judgeKey(), first.judgeKey())
                || !Objects.equals(j.judgeReleaseId(), first.judgeReleaseId())
                || (j.judgeKey() == null) != (j.judgeReleaseId() == null)
                || j.agentKey().equals(j.judgeKey()))
            throw Fault.invalid("需同组题集、同裁判、明细完整的不同 LIVE 批次");
        Set<String> ids = new HashSet<>();
        for (var q : suite.questions()) ids.add(q.id());
        for (var s : d.samples()) {
            if (!ids.remove(s.trace().id())
                    || s.trace().runId() == null
                    || !runs.add(s.trace().runId())) throw Fault.invalid("缺少独立的运行号或样本与题集不对应");
        }
    }

    private static void split(Suite a, Suite b) {
        if (a.id().equals(b.id()) || !a.policy().equals(b.policy()))
            throw Fault.invalid("需两个独立题集且评分规则一致");
        Set<String> devIds = new HashSet<>(), texts = new HashSet<>();
        for (var s : List.of(a, b)) {
            for (var q : s.questions()) {
                String family = FAMILY.matcher(q.id().toLowerCase(Locale.ROOT)).replaceFirst("");
                String msg =
                        PUNCTUATION.matcher(RuleEvaluator.normalize(q.message())).replaceAll("");
                if (s == a) devIds.add(family);
                if ((s == b && devIds.contains(family)) || msg.isEmpty() || !texts.add(msg))
                    throw Fault.invalid("跨组题号族重叠或题面重复，请按工单来源划分");
            }
        }
    }

    private static void validateRoutes(List<Route> routes, int n, int m) {
        if (routes == null || routes.isEmpty() || routes.size() > 8)
            throw Fault.invalid("请配置 1–8 个业务分组");
        Set<String> names = new HashSet<>();
        Set<Integer> dev = new HashSet<>(), hold = new HashSet<>();
        for (var r : routes) {
            if (r == null
                    || r.business() == null
                    || !r.business().matches("[A-Z][A-Z0-9_]{0,31}")
                    || !names.add(r.business())
                    || !(r.quality() > 0
                            && r.cost() >= 0
                            && r.latency() >= 0
                            && Math.abs(r.quality() + r.latency() + r.cost() - 1) <= 1e-12))
                throw Fault.invalid("业务短码须唯一，仅限大写字母、数字、下划线。质量权重为正，各权重非负且和为 1");
            cover(r.development(), dev, n);
            cover(r.holdout(), hold, m);
        }
        if (dev.size() != n || hold.size() != m) throw Fault.invalid("所有题目必须归入一个业务分组，不允许挑题");
    }

    private static void cover(List<Integer> indices, Set<Integer> seen, int size) {
        if (indices == null || indices.size() < 2 || indices.size() > size)
            throw Fault.invalid("每组每套至少两题");
        for (var i : indices)
            if (i == null || i < 1 || i > size || !seen.add(i))
                throw Fault.invalid("题序应从 1 开始且不可重复");
    }
}
