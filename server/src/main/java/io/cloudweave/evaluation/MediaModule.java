package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Verifies annotated OCR/ASR evidence. Binary media and recognition credentials stay outside the
 * assessment service. Durations use one monotonic clock per observation.
 */
@Component
final class MediaModule implements EvaluationModule<MediaModule.Input> {
    enum Source {
        IMAGE,
        SPEECH
    }

    record Entity(Source source, String value, String replaces) {}

    record Clip(
            String imageText,
            String ocr,
            String transcript,
            String asr,
            List<Entity> entities,
            String answer,
            String caseId,
            Long speechEndMs,
            Long firstAudioMs,
            Long interruptMs,
            Long stoppedMs) {}

    record Input(
            Double maxImageCer,
            Double maxSpeechCer,
            Integer maxFirstAudioMs,
            Integer maxStopMs,
            List<Clip> cases) {}

    record Alignment(int edits, int reference, double cer) {}

    record Evidence(
            int index,
            Alignment visual,
            Alignment speech,
            int entities,
            int supported,
            int corrections,
            int corrected,
            Long firstMs,
            Long stopMs,
            List<String> alerts) {}

    private static final Pattern SPACE = Pattern.compile("(?<=\\p{IsHan}) (?=\\p{IsHan})");
    private static final int MAX_TEXT = 512;
    private static final long MAX_CELLS = 4_000_000L;

    public String kind() {
        return "MEDIA";
    }

    public int phase() {
        return 46;
    }

    public String title() {
        return "图文与语音证据对齐";
    }

    public String hint() {
        return "填入金标、OCR/ASR 观测与同一时钟的毫秒时间。需要指定实体来源，旧值用 replaces。可将所有 answer 换为同一个回放任务的"
                   + " caseId。仅判定提取结果，不上传媒体。";
    }

    public Class<Input> inputType() {
        return Input.class;
    }

    public Object example() {
        return new Input(
                0.1,
                0.1,
                1000,
                200,
                List.of(
                        new Clip(
                                "青禾南区",
                                "青 禾 南 区",
                                "请改成北区",
                                "请改成北区",
                                List.of(
                                        new Entity(Source.SPEECH, "北区", "南区"),
                                        new Entity(Source.IMAGE, "青禾", null)),
                                "已按青禾北区办理",
                                null,
                                1365L,
                                1746L,
                                2135L,
                                2254L)));
    }

    @Override
    public Assessment assess(Input i, EvaluationContext context) {
        if (i == null
                || !ratio(i.maxImageCer())
                || !ratio(i.maxSpeechCer())
                || !duration(i.maxFirstAudioMs())
                || !duration(i.maxStopMs())
                || i.cases() == null
                || i.cases().isEmpty()
                || i.cases().size() > 32)
            throw Fault.invalid("要求 1–32 个案例、0–1 错误率和 1–60000 毫秒延迟上限");
        var clips = i.cases();
        var replay = answers(context);
        var stats = new Totals();
        long work = 0;
        for (var row : clips) {
            if (row == null
                    || row.entities() == null
                    || row.entities().isEmpty()
                    || row.entities().size() > 16) throw Fault.invalid("每个案例应有 1–16 个实体");
            var image = pair(row.imageText(), row.ocr());
            var speech = pair(row.transcript(), row.asr());
            if (image == null && speech == null) throw Fault.invalid("至少提供一组图文或语音观测");
            if (image != null) work += image.cells();
            if (speech != null) work += speech.cells();
            if (work > MAX_CELLS) throw Fault.invalid("文本对齐规模过大，请拆批");
            var answer = response(row, replay);
            stats.accept(i, row, image, speech, answer);
        }
        return stats.finish();
    }

    private static boolean ratio(Double x) {
        return x != null && x >= 0 && x <= 1;
    }

    private static boolean duration(Integer x) {
        return x != null && x > 0 && x <= 60000;
    }

    private static Map<String, String> answers(EvaluationContext ctx) {
        if (ctx.jobs().isEmpty()) return null;
        if (ctx.jobs().size() != 1) throw Fault.invalid("只支持一个回放任务");
        var detail = ctx.jobs().getFirst();
        if (!detail.job().complete() || detail.job().live()) throw Fault.invalid("请使用已完成且含回答的回放批次");
        var answers = new HashMap<String, String>();
        for (var sample : detail.samples()) {
            var trace = sample.trace();
            if ("completed".equals(trace.status())) answers.put(trace.id(), trace.answer());
        }
        return answers;
    }

    private static String response(Clip c, Map<String, String> replay) {
        if (replay == null && c.caseId() != null
                || replay != null && (c.answer() != null || c.caseId() == null))
            throw Fault.invalid("回答与回放题号不能混用");
        var raw = replay == null ? c.answer() : replay.remove(c.caseId());
        String normalized = raw == null || raw.length() > 16000 ? "" : canonical(raw);
        if (normalized.isEmpty()) throw Fault.invalid("缺少有效回答或存在重复题号");
        return normalized;
    }

    private static String canonical(String raw) {
        // Remove OCR spacing between Han characters. Keep boundaries between Latin identifiers.
        return SPACE.matcher(RuleEvaluator.normalize(raw)).replaceAll("");
    }

    private record Pair(String ref, String observed) {
        long cells() {
            return (long) ref.length() * observed.length();
        }

        Alignment alignment() {
            int n = ref.codePointCount(0, ref.length());
            int edits = distance(ref, observed);
            return new Alignment(edits, n, (double) edits / n);
        }
    }

    private static Pair pair(String ref, String observed) {
        if (ref == null && observed == null) return null;
        if (ref == null
                || ref.length() > MAX_TEXT
                || observed == null
                || observed.length() > MAX_TEXT
                || canonical(ref).isEmpty())
            throw Fault.invalid("每种媒体需同时填金标和提取文本，各最多 512 字符。空识别用空字符串");
        return new Pair(canonical(ref), canonical(observed));
    }

    /** Exact Levenshtein edit count over code points. Only two rolling rows are retained. */
    static int distance(String a, String b) {
        if (a.equals(b)) return 0;
        int[] x = a.codePoints().toArray(), y = b.codePoints().toArray();
        var prev = new int[y.length + 1];
        var next = new int[y.length + 1];
        for (int j = 0; j <= y.length; j++) prev[j] = j;
        for (int i = 1; i <= x.length; i++) {
            next[0] = i;
            for (int j = 1; j <= y.length; j++) {
                int change = prev[j - 1] + (x[i - 1] == y[j - 1] ? 0 : 1);
                next[j] = Math.min(change, 1 + Math.min(prev[j], next[j - 1]));
            }
            int[] swap = prev;
            prev = next;
            next = swap;
        }
        return prev[y.length];
    }

    private static String term(String value) {
        if (value == null || value.length() > 80 || canonical(value).isEmpty())
            throw Fault.invalid("实体值无效或超过 80 字符");
        return canonical(value);
    }

    private static boolean has(String text, String target) {
        return RuleEvaluator.contains(text, target);
    }

    private static boolean inReference(Pair p, String term) {
        return p != null && has(p.ref, term);
    }

    private static long timestamp(Long time) {
        if (time == null || time < 0 || time > 86_400_000) throw Fault.invalid("时钟应为同一日内的相对毫秒数");
        return time;
    }

    private static Long first(Clip c, boolean speech) {
        if (!speech) {
            if (c.speechEndMs() != null
                    || c.firstAudioMs() != null
                    || c.interruptMs() != null
                    || c.stoppedMs() != null) throw Fault.invalid("纯图片案例不能填写语音时钟");
            return null;
        }
        long ms = timestamp(c.firstAudioMs()) - timestamp(c.speechEndMs());
        if (ms < 0) throw Fault.invalid("首音不能早于用户发言结束");
        return ms;
    }

    private static Long stop(Clip c) {
        if (c.interruptMs() == null && c.stoppedMs() == null) return null;
        long interruption = timestamp(c.interruptMs());
        if (interruption < c.firstAudioMs()) throw Fault.invalid("打断时间早于首音");
        if (c.stoppedMs() == null) return null;
        long delay = timestamp(c.stoppedMs()) - interruption;
        if (delay < 0) throw Fault.invalid("停播时间早于打断");
        return delay;
    }

    private static final class Totals {
        final List<Evidence> items = new ArrayList<>();
        final Set<String> alerts = new LinkedHashSet<>();
        final List<Long> firstLatencies = new ArrayList<>(), stopLatencies = new ArrayList<>();
        int imageEdits,
                imageChars,
                speechEdits,
                speechChars,
                entities,
                supported,
                corrections,
                applied,
                interruptions,
                stops;

        void accept(Input config, Clip c, Pair image, Pair speech, String answer) {
            var issues = new LinkedHashSet<String>();
            Alignment visual = null, audio = null;
            if (image != null) {
                visual = image.alignment();
                imageEdits += visual.edits();
                imageChars += visual.reference();
                if (visual.cer() > config.maxImageCer()) issues.add("图文字符错误率超限");
            }
            if (speech != null) {
                audio = speech.alignment();
                speechEdits += audio.edits();
                speechChars += audio.reference();
                if (audio.cer() > config.maxSpeechCer()) issues.add("语音字符错误率超限");
            }
            int hit = 0, changed = 0, fixed = 0;
            var active = new HashSet<String>();
            var old = new HashSet<String>();
            for (var e : c.entities()) {
                if (e == null || e.source() == null) throw Fault.invalid("缺少实体来源");
                var pair = e.source() == Source.IMAGE ? image : speech;
                String value = term(e.value());
                if (!inReference(pair, value) || !active.add(value))
                    throw Fault.invalid("实体重复或未出现在指定金标");
                boolean present = has(pair.observed, value) && has(answer, value);
                if (present) hit++;
                else issues.add("提取结果或最终回答缺少指定实体");
                if (e.replaces() != null) {
                    String previous = term(e.replaces());
                    if (!inReference(image, previous) && !inReference(speech, previous)
                            || !old.add(previous)) throw Fault.invalid("更正前的实体不在金标中或重复");
                    changed++;
                    if (present && !has(answer, previous)) fixed++;
                    else issues.add("更正未生效或仍在使用旧值");
                }
            }
            if (!Collections.disjoint(active, old)) throw Fault.invalid("旧值与当前实体冲突");
            supported += hit;
            entities += active.size();
            corrections += changed;
            applied += fixed;
            Long first = first(c, speech != null), stop = stop(c);
            if (first != null) {
                firstLatencies.add(first);
                if (first > config.maxFirstAudioMs()) issues.add("首音延迟超限");
            }
            if (c.interruptMs() != null) {
                interruptions++;
                if (stop == null) issues.add("打断后缺少停播证据");
                else {
                    stopLatencies.add(stop);
                    if (stop <= config.maxStopMs()) stops++;
                    else issues.add("打断后停播超时");
                }
            }
            alerts.addAll(issues);
            items.add(
                    new Evidence(
                            items.size() + 1,
                            visual,
                            audio,
                            active.size(),
                            hit,
                            changed,
                            fixed,
                            first,
                            stop,
                            List.copyOf(issues)));
        }

        private static double p95(List<Long> numbers) {
            numbers.sort(null);
            return numbers.get((int) Math.ceil(numbers.size() * .95) - 1);
        }

        Assessment finish() {
            var metrics = new LinkedHashMap<String, Double>();
            metrics.put("实体取证命中率", (double) supported / entities);
            if (imageChars > 0) metrics.put("图文字符错误率", (double) imageEdits / imageChars);
            if (speechChars > 0) metrics.put("语音字符错误率", (double) speechEdits / speechChars);
            if (corrections > 0) metrics.put("更正采用率", (double) applied / corrections);
            if (interruptions > 0) metrics.put("打断达标率", (double) stops / interruptions);
            if (!firstLatencies.isEmpty()) metrics.put("首音P95毫秒", p95(firstLatencies));
            if (!stopLatencies.isEmpty()) metrics.put("已观测停播P95毫秒", p95(stopLatencies));
            return new Assessment(
                    alerts.isEmpty(), metrics, List.copyOf(alerts), List.copyOf(items));
        }
    }
}
