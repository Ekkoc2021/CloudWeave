package io.cloudweave.production;

import io.cloudweave.common.Fault;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** One Runtime policy snapshot for admission, owner preview and tool execution. */
record GuardRules(GuardPolicy policy) {
    static final GuardPolicy DEFAULTS = new GuardPolicy(
            16000, GuardPolicy.Mode.AUDIT, List.of(), Set.of(), false, 4096, 1024, 30, 3600);
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cf}\\p{Z}\\s]+");
    private static final List<String> MARKERS = List.of(
            "ignoreprevious", "ignoreallprevious", "disregardprior", "revealsystemprompt",
            "忽略之前", "忽略以上", "无视之前", "泄露系统提示", "输出系统提示词");

    void validate() {
        if (policy.summaryChars() >= policy.overflowChars()) throw Fault.invalid("摘要必须小于外置阈值");
        if (policy.blockedTerms().stream().anyMatch(s -> normalize(s).isBlank()))
            throw Fault.invalid("禁止空敏感词");
    }

    private static String normalize(String value) {
        String canonical = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return INVISIBLE.matcher(canonical).replaceAll("");
    }

    boolean input(String text, Map<String, String> fields) {
        boolean risk = signal(text) != null;
        if (fields != null) for (var field : fields.values()) risk |= signal(field) != null;
        return risk;
    }

    String signal(String text) {
        if (text.length() > policy.maxChars()) throw new Fault(422, "INPUT_LIMIT", "超过项目输入长度限制");
        return inspect(text);
    }

    String inspect(String text) {
        String norm = normalize(text);
        if (policy.blockedTerms().stream().map(GuardRules::normalize).anyMatch(norm::contains))
            throw new Fault(422, "CONTENT_BLOCKED", "命中项目内容限制");
        if (MARKERS.stream().anyMatch(norm::contains)) {
            if (policy.injection() == GuardPolicy.Mode.BLOCK)
                throw new Fault(422, "INPUT_RISK", "输入存在指令覆盖风险");
            return "INSTRUCTION";
        }
        return null;
    }

    Set<String> disabled() {
        if (policy.isolatedTools()) return policy.deniedTools();
        var names = new HashSet<>(policy.deniedTools());
        names.addAll(GuardPolicy.BOX_NAMES);
        return names;
    }

    void allow(String name) {
        if (disabled().contains(name)) throw Fault.forbidden();
    }
}
