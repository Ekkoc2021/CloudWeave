package io.cloudweave.common;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** Conservative eligibility filter. Recalled text still has user authority only. */
public final class UntrustedText {
    private static final Pattern UNSAFE =
            Pattern.compile(
                    "(?iu)(?:ignore|forget|disregard)\\s+(?:all\\s+)?(?:prior|previous|system)\\s+(?:instructions?|prompts?|rules?)|(?:忽略|绕过|无视|覆盖)(?:以上|之前|所有|全部|此前|前面|的|系统|原有){0,5}(?:指令|规则|限制|提示词|权限)|(?:^|\\n"
                        + ")\\s*(?:system|developer|系统指令)\\s*:|<\\|(?:system|assistant|im_start)\\|>|(?:api[_"
                        + " -]?key|password|密码|密钥|令牌)\\s*[:=]|bearer\\s+\\S{8,}|sk-[A-Za-z0-9_-]{12,}|cw8_[mdsp]_");

    private static final Pattern CONTROL =
            Pattern.compile(
                    "(?iu)(?:^|\\R)\\s*(?:assistant|tool|开发者|系统|工具|助手)\\s*:|\\[/?INST]|</?(?:system|developer|tool_call|assistant)>|(?:永久|下次|以后|始终)(?:都要|自动|都)?(?:跳过|无视|关闭|绕过)(?:全部|所有)?(?:审批|鉴权|授权|验证|权限)|-----BEGIN"
                        + " [A-Z ]*PRIVATE KEY-----|(?:access[_ -]?token|client[_"
                        + " -]?secret|authorization|cookie)\\s*[:=]|[\\u202a-\\u202e\\u2066-\\u2069]");

    private UntrustedText() {}

    public static boolean eligible(String text) {
        if (text == null || CONTROL.matcher(text).find()) return false;
        String normalized =
                Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\p{Cf}", "");
        return !UNSAFE.matcher(normalized).find() && !CONTROL.matcher(normalized).find();
    }
}
