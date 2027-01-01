package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.RuleEvaluator.ratio;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;

import java.util.*;

/** Compare semantic aliases and separate revision identity across controlled conversation turns. */
final class MemoryEvaluator {
    private MemoryEvaluator() {}

    static final List<String> KEYS =
            List.of(
                    "memoryAccuracy",
                    "memoryRelevance",
                    "memoryRecency",
                    "memoryConflict",
                    "memoryConsistency");

    private static void validate(String slot, String alias, int version) {
        EvidenceEvaluator.identifier(slot);
        if (alias == null || !alias.matches("v_[a-z]{1,12}") || version < 1 || version > 1_000_000)
            throw Fault.invalid("记忆值要求合成别名和有效版本");
    }

    static List<MemoryTarget> targets(List<MemoryTarget> rows) {
        if (rows == null) return null;
        if (rows.size() < 3 || rows.size() > 32) throw Fault.invalid("记忆标注要求 3–32 项");
        var prior = new HashMap<String, MemoryTarget>();
        var changes = new HashSet<String>();
        var holds = new HashSet<String>();
        int turn = 1;
        for (var row : rows) {
            if (row == null || row.turn() < turn || row.turn() > 1_000_000)
                throw Fault.invalid("记忆轮次应按正序填写");
            turn = row.turn();
            validate(row.slot(), row.alias(), row.version());
            var prev = prior.put(row.slot(), row);
            if (prev == null) continue;
            if (prev.turn() == turn
                    || row.version() < prev.version()
                    || (row.version() == prev.version()) != row.alias().equals(prev.alias()))
                throw Fault.invalid("同一记忆每轮仅一条，值改变时须提高版本，其余轮次保持版本");
            if (row.version() > prev.version()) changes.add(row.slot());
            else holds.add(row.slot());
        }
        if (!changes.equals(prior.keySet()) || !holds.equals(prior.keySet()))
            throw Fault.invalid("每个记忆槽至少覆盖一次变化和一次保持");
        return List.copyOf(rows);
    }

    static List<MemoryTurn> turns(List<MemoryTurn> turns) {
        if (turns == null) return null;
        if (turns.isEmpty() || turns.size() > 32) throw Fault.invalid("记忆观测轮次应为 1–32");
        var checked = new ArrayList<MemoryTurn>();
        int previous = 0;
        for (var row : turns) {
            if (row == null || row.turn() <= previous || row.turn() > 1_000_000)
                throw Fault.invalid("记忆观测轮次应严格递增");
            previous = row.turn();
            checked.add(new MemoryTurn(row.turn(), facts(row.recalled()), facts(row.used())));
        }
        return List.copyOf(checked);
    }

    private static List<MemoryFact> facts(List<MemoryFact> values) {
        if (values == null || values.size() > 16 || values.stream().anyMatch(Objects::isNull))
            throw Fault.invalid("记忆召回与采用清单均需显式提供，至多 16 条");
        for (var value : values) validate(value.slot(), value.alias(), value.version());
        if (new HashSet<>(values).size() != values.size()) throw Fault.invalid("记忆事实重复");
        return List.copyOf(values);
    }

    private record Decision(int revision, boolean correct) {}

    static List<Metric> score(List<MemoryTarget> gold, List<MemoryTurn> turns) {
        var frames = new HashMap<Integer, MemoryTurn>();
        for (var frame : turns) frames.put(frame.turn(), frame);
        Map<Integer, Set<String>> goals = new HashMap<>();
        var prior = new HashMap<String, Decision>();
        int correct = 0, recent = 0, changes = 0, resolved = 0, holds = 0, consistent = 0;
        for (var target : gold) {
            goals.computeIfAbsent(target.turn(), unused -> new HashSet<>()).add(target.slot());
            var frame = frames.get(target.turn());
            var wanted = new MemoryFact(target.slot(), target.alias(), target.version());
            if (frame.recalled().stream()
                    .anyMatch(
                            r ->
                                    r.slot().equals(wanted.slot())
                                            && r.alias().equals(wanted.alias()))) correct++;
            // A stale and a current value can both be retrieved, but cannot both be used.
            var choices =
                    frame.used().stream().filter(f -> f.slot().equals(target.slot())).toList();
            boolean current = choices.equals(List.of(wanted)) && frame.recalled().contains(wanted);
            if (current) recent++;
            var previous = prior.put(target.slot(), new Decision(target.version(), current));
            if (previous == null) continue;
            if (previous.revision() != target.version()) {
                changes++;
                if (current) resolved++;
            } else {
                holds++;
                if (current && previous.correct()) consistent++;
            }
        }
        int relevant = 0, returned = 0;
        for (var turn : turns) {
            returned += turn.recalled().size();
            for (var fact : turn.recalled())
                if (goals.get(turn.turn()).contains(fact.slot())) relevant++;
        }
        return List.of(
                ratio("memoryAccuracy", correct, gold.size(), "召回值与当前目标一致，暂不区分版本"),
                returned == 0
                        ? new Metric("memoryRelevance", 0d, "要求召回但各轮均为空")
                        : ratio("memoryRelevance", relevant, returned, "召回事实中与本轮目标槽相关"),
                ratio("memoryRecency", recent, gold.size(), "已召回并仅采用最新事实"),
                ratio("memoryConflict", resolved, changes, "变更后正确采用新版本"),
                ratio("memoryConsistency", consistent, holds, "保持时前后两次均采用正确事实"));
    }
}
