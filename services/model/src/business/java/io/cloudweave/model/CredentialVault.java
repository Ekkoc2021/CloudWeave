package io.cloudweave.model;

import io.cloudweave.common.Fault;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/** Versioned envelopes. A copied blob cannot be used for a different tenant, pool or key slot. */
final class CredentialVault {
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    CredentialVault(String encoded) {
        byte[] raw = encoded == null ? new byte[0] : Base64.getDecoder().decode(encoded);
        if (raw.length != 32) throw new IllegalArgumentException("Configure a 32-byte model vault key");
        key = new SecretKeySpec(raw, "AES");
        java.util.Arrays.fill(raw, (byte) 0);
    }

    String seal(String scope, String value) {
        var nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] encrypted = transform(Cipher.ENCRYPT_MODE, nonce, scope, value.getBytes(StandardCharsets.UTF_8));
        return "v1." + Base64.getEncoder().encodeToString(ByteBuffer.allocate(12 + encrypted.length)
                .put(nonce).put(encrypted).array());
    }

    String open(String scope, String sealed) {
        if (sealed == null || !sealed.startsWith("v1.")) throw unavailable();
        try {
            var buffer = ByteBuffer.wrap(Base64.getDecoder().decode(sealed.substring(3)));
            if (buffer.remaining() < 29) throw unavailable();
            var nonce = new byte[12];
            buffer.get(nonce);
            var data = new byte[buffer.remaining()];
            buffer.get(data);
            return new String(transform(Cipher.DECRYPT_MODE, nonce, scope, data), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    private byte[] transform(int mode, byte[] nonce, String scope, byte[] data) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(("model-v1/" + scope).getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw unavailable();
        }
    }

    private static Fault unavailable() {
        return new Fault(503, "MODEL_VAULT", "模型凭证不可用，请检查部署密钥与配置版本");
    }
}
