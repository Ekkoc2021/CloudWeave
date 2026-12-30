package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

class LoginPolicyTest {
    @Test
    void authenticatorMatchesPublishedRfc6238SixDigitSuffixes() {
        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        assertThat(LoginOtp.base32(secret)).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        assertThat(LoginOtp.code(secret, 59 / 30)).isEqualTo("287082");
        assertThat(LoginOtp.code(secret, 1111111109 / 30)).isEqualTo("081804");
        assertThat(LoginOtp.code(secret, 20000000000L / 30)).isEqualTo("353130");
    }

    @Test
    void encryptedFactorIsBoundToItsAccountAndSingleUse() {
        LoginOtp otp = new LoginOtp(new byte[32]);
        byte[] seed = otp.generate();
        String sealed = otp.seal("operator", seed);
        String given = LoginOtp.code(seed, 10);
        assertThat(otp.check("operator", sealed, given, null, 300)).isEqualTo(10);
        assertThatThrownBy(() -> otp.check("other", sealed, given, null, 300))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> otp.check("operator", sealed, given, 11L, 300))
                .isInstanceOf(Fault.class);
    }

    @Test
    void acceptsUnicodeButNeverTruncatesUtf8() {
        var policy = new LoginPolicy("", 4, false, "", 8);
        String value = "网".repeat(24);
        String hash = policy.encode(value, "ops");
        assertThat(policy.matches(value, hash)).isTrue();
        assertThat(policy.matches(value + "x", hash)).isFalse();
        assertThatThrownBy(() -> policy.encode(value + "x", "ops")).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> policy.encode("onlyshort", "ops")).isInstanceOf(Fault.class);
    }

    @Test
    void setupCannotReuseServiceCredentialOrRunWithoutItsKey() {
        String value = Credential.generate(false).substring(6);
        var access =
                new Access(
                        List.of(
                                new Access.Client(
                                        "line-a", "portal", "owner", value, true, null, null)));
        assertThatThrownBy(() -> new LoginPolicy(value, 8, false, "", 10).verifyIsolation(access))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginPolicy("", 8, false, "", 10).verifySetup(""))
                .isInstanceOf(Fault.class);
        assertThatThrownBy(() -> new LoginPolicy("", 8, true, "", 10))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
