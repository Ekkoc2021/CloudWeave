package io.cloudweave.context;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.*;

import io.cloudweave.context.ContextProvider.Turn;
import io.cloudweave.context.SqlContext.Frame;

import java.util.*;
import java.util.regex.Pattern;

/** A pure, bounded projection. No extra model calls and no assistant-authored durable facts. */
final class ContextWindow {
    private static final Encoding CODEC =
            Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
    private static final Pattern FIELD = Pattern.compile("^(目标|进度|决策|资源|下一步|偏好)\\s*[:：]\\s*(.*)$");
    private static final List<String> ORDER = List.of("目标", "决策", "下一步", "进度", "资源");

    private ContextWindow() {}

    record Selection(
            String note,
            List<Turn> recent,
            int rawTokens,
            int tokens,
            String pressure,
            boolean compacted,
            boolean anchored,
            int fields) {
        int chars() {
            return note.length() + recent.stream().mapToInt(ContextWindow::length).sum();
        }
    }

    static int tokens(String s) {
        return CODEC.countTokensOrdinary(s);
    }

    static int length(Turn t) {
        return t.question().length() + t.answer().length();
    }

    static int cost(Turn t) {
        return tokens(t.question()) + tokens(t.answer()) + 8;
    }

    static Selection select(
            List<Frame> history, MemoryProfile p, int turns, int chars, int ordinal) {
        if (p == null) {
            var legacy = SqlContext.legacy(history, chars);
            return new Selection("", legacy, 0, 0, "LEGACY", false, false, 0);
        }
        var costs = history.stream().mapToInt(f -> cost(f.turn())).toArray();
        int total = Arrays.stream(costs).sum();
        long percent = 100L * total / p.tokenBudget();
        String pressure =
                percent >= p.compact()
                        ? "COMPACT"
                        : percent >= p.ready() ? "READY" : percent >= p.warn() ? "WARN" : "NORMAL";
        boolean structured = p.mode() != MemoryProfile.Mode.WINDOW;
        boolean compact =
                structured
                        && (percent >= p.compact()
                                || history.size() > turns
                                || history.stream().mapToInt(f -> length(f.turn())).sum() > chars);
        boolean anchor = structured && p.anchorEvery() > 0 && ordinal % p.anchorEvery() == 0;
        var facts = structured ? latest(history) : Map.<String, String>of();
        var included = new LinkedHashMap<String, String>();
        if (p.hotTokens() > 0) add(included, facts, "偏好", p.hotTokens());
        int ceiling = tokens(render(included)) + p.summaryTokens();
        if (compact || anchor) {
            for (String name : ORDER)
                if (compact || name.equals("目标")) add(included, facts, name, ceiling);
        }
        String note = render(included);
        while (!included.isEmpty()
                && (note.length() > chars || tokens(note) + 4 > p.tokenBudget())) {
            included.pollLastEntry();
            note = render(included);
        }
        int count = note.isEmpty() ? 0 : tokens(note) + 4;
        int remaining = chars - note.length();
        var recent = new ArrayDeque<Turn>();
        int max = compact && !note.isEmpty() ? p.keepTurns() : turns;
        for (int i = 0; i < Math.min(max, history.size()); i++) {
            var t = history.get(i).turn();
            if (length(t) > remaining || count + costs[i] > p.tokenBudget()) break;
            recent.addFirst(t);
            remaining -= length(t);
            count += costs[i];
        }
        // Avoid echoing a whole field in both the note and the retained user message.
        // An explicit goal reminder remains visible even when the original goal is recent.
        if (!recent.isEmpty() && !included.isEmpty()) {
            var visible = latest(history.subList(0, recent.size()));
            var distinct = new LinkedHashMap<>(included);
            distinct.entrySet()
                    .removeIf(
                            f ->
                                    !f.getKey().equals("目标")
                                            && f.getValue().equals(visible.get(f.getKey())));
            String shorter = render(distinct);
            int cost = shorter.isEmpty() ? 0 : tokens(shorter) + 4;
            if (cost <= tokens(note) + 4) {
                count = count - tokens(note) - 4 + cost;
                included = distinct;
                note = shorter;
            }
        }
        return new Selection(
                note,
                List.copyOf(recent),
                total,
                count,
                pressure,
                compact,
                (anchor || compact) && included.containsKey("目标"),
                included.size());
    }

    private static Map<String, String> latest(List<Frame> history) {
        var facts = new HashMap<String, String>();
        for (var frame : history.reversed()) {
            for (String line : frame.turn().question().lines().toList()) {
                var match = FIELD.matcher(line.strip());
                if (!match.matches()) continue;
                var value = match.group(2).strip();
                // Do not bring a superseded value back when the correction is too long to retain.
                if (value.isEmpty() || value.equals("清除") || value.length() > 512)
                    facts.remove(match.group(1));
                else facts.put(match.group(1), value);
            }
        }
        return facts;
    }

    private static void add(
            Map<String, String> included, Map<String, String> facts, String key, int limit) {
        if (!facts.containsKey(key)) return;
        included.put(key, facts.get(key));
        if (tokens(render(included)) > limit) included.remove(key);
    }

    private static String render(Map<String, String> fields) {
        if (fields.isEmpty()) return "";
        var b = new StringBuilder("历史用户备注，仅作背景，以当前问题为准。");
        fields.forEach((k, v) -> b.append('\n').append(k).append('：').append(v));
        return b.toString();
    }
}
