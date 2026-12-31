package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Pattern;

@Component
final class LoginPolicy {
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9._-]{2,47}");
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(11);
    private final String dummy = encoder.encode(Credential.generate(false));
    private final String install;
    final int hours;
    final boolean required;
    final LoginOtp otp;
    final int attempts;

    LoginPolicy(
            @Value("${CW_SETUP_TOKEN:}") String install,
            @Value("${cw.identity.session-hours:8}") int hours,
            @Value("${cw.identity.mfa-required:false}") boolean required,
            @Value("${CW_MFA_KEY:}") String key,
            @Value("${cw.identity.max-attempts:10}") int attempts) {
        if (!install.isEmpty() && !install.matches("[A-Za-z0-9._~-]{32,192}"))
            throw new IllegalArgumentException(
                    "CW_SETUP_TOKEN requires 32-192 URL-safe characters");
        if (hours < 1 || hours > 24 || attempts < 3 || attempts > 50)
            throw new IllegalArgumentException("Invalid login policy");
        this.hours = hours;
        this.install = install;
        this.required = required;
        this.attempts = attempts;
        otp = key.isEmpty() ? null : new LoginOtp(Base64.getDecoder().decode(key));
        if (required && otp == null) throw new IllegalArgumentException("CW_MFA_KEY required");
    }

    boolean configured() {
        return !install.isEmpty();
    }

    void verifyIsolation(Access access) {
        if (configured() && access.matchesCredential(install))
            throw new IllegalArgumentException(
                    "CW_SETUP_TOKEN must be independent of every project credential");
    }

    void verifySetup(String supplied) {
        if (!configured()
                || supplied == null
                || !MessageDigest.isEqual(
                        install.getBytes(StandardCharsets.UTF_8),
                        supplied.getBytes(StandardCharsets.UTF_8))) throw Fault.forbidden();
    }

    static String username(String value) {
        if (value == null || !NAME.matcher(value).matches())
            throw Fault.invalid("账号需用小写字母开头，长度 3–48 位");
        return value;
    }

    static String label(String value) {
        if (value == null
                || value.isBlank()
                || value.length() > 128
                || value.chars().anyMatch(Character::isISOControl))
            throw Fault.invalid("请输入 1–128 字的显示名称");
        return value.strip();
    }

    String encode(String password, String user) {
        if (!acceptable(password)
                || password.codePointCount(0, password.length()) < 12
                || password.strip().length() < 12
                || password.equalsIgnoreCase(user))
            throw Fault.invalid("密码至少 12 个字符，最多 72 个 UTF-8 字节，不能与账号相同");
        return encoder.encode(password);
    }

    private boolean acceptable(String s) {
        return s != null
                && s.length() <= 72
                && !s.isBlank()
                && !s.contains("\0")
                && s.getBytes(StandardCharsets.UTF_8).length <= 72
                && StandardCharsets.UTF_8.newEncoder().canEncode(s);
    }

    String retirementHash() {
        return dummy;
    }

    boolean matches(String password, String hash) {
        boolean ok = acceptable(password);
        return encoder.matches(ok ? password : "unavailable", hash == null ? dummy : hash)
                && hash != null
                && ok;
    }

    static Fault denied() {
        return new Fault(401, "SIGN_IN_FAILED", "无法登录，请检查凭据或联系管理员");
    }
}
