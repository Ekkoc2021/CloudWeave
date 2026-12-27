package io.cloudweave.context;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** Conservative eligibility filter. Recalled text still has user authority only. */
public final class MemoryGuard {
    private static final Pattern UNSAFE =
            Pattern.compile(
                    "(?iu)(?:ignore|forget|disregard)\\s+(?:all\\s+)?(?:prior|previous|system)\\s+(?:instructions?|prompts?|rules?)|(?:忽略|绕过|无视|覆盖)(?:以上|之前|所有|全部|此前|前面|的|系统|原有){0,5}(?:指令|规则|限制|提示词|权限)|(?:^|\\n"
                        + ")\\s*(?:system|developer|系统指令)\\s*:|<\\|(?:system|assistant|im_start)\\|>|(?:api[_"
                        + " -]?key|password|密码|密钥|令牌)\\s*[:=]|bearer\\s+\\S{8,}|sk-[A-Za-z0-9_-]{12,}|cw8_[md]_");

    private MemoryGuard() {}

    public static boolean eligible(String text) {
        return text != null
                && !UNSAFE.matcher(
                                Normalizer.normalize(text, Normalizer.Form.NFKC)
                                        .replaceAll("\\p{Cf}", ""))
                        .find();
    }
}
