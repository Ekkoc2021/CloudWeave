package io.cloudweave.identity;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** Random opaque credentials are displayed once. Only a lookup digest reaches PostgreSQL. */
final class Credential {
    private static final SecureRandom RANDOM = new SecureRandom();

    private Credential() {}

    static String generate(boolean delegated) {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return (delegated ? "cw8_d_" : "cw8_m_")
                + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String digest(String token) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
