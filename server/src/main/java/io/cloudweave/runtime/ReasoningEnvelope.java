package io.cloudweave.runtime;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/** Ephemeral provider data. Version and deployment namespace are authenticated with the frame. */
final class ReasoningEnvelope {
    static final int CHARS = 4096;
    static final int SECONDS = 120;
    private static final int NONCE = 12;
    private static final int HEADER = 40; // run UUID, event UUID, absolute expiry in milliseconds
    private static final SecureRandom RANDOM = new SecureRandom();

    record Part(UUID run, UUID id, Instant expires, String text) {
        @Override public String toString() { return "Reasoning part [redacted]"; }
    }

    private final SecretKeySpec key;
    private final byte[] context;

    ReasoningEnvelope(String encoded, String topic) {
        byte[] raw = Base64.getDecoder().decode(encoded);
        if (raw.length != 32) throw new IllegalArgumentException("CW_REASONING_KEY requires 32 random bytes");
        key = new SecretKeySpec(raw, "AES");
        context = topic.getBytes(StandardCharsets.UTF_8);
    }

    String seal(Part part) throws GeneralSecurityException {
        byte[] text = part.text().getBytes(StandardCharsets.UTF_8);
        var data = ByteBuffer.allocate(HEADER + text.length);
        putId(data, part.run());
        putId(data, part.id());
        data.putLong(part.expires().toEpochMilli()).put(text);
        byte[] nonce = new byte[NONCE];
        RANDOM.nextBytes(nonce);
        var encrypted = cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(data.array());
        return Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(NONCE + encrypted.length).put(nonce).put(encrypted).array());
    }

    Part open(String frame, Instant now) throws GeneralSecurityException {
        if (frame.length() > 18000) throw new IllegalArgumentException("Oversize frame");
        byte[] bytes = Base64.getDecoder().decode(frame);
        if (bytes.length < HEADER + NONCE + 16) throw new IllegalArgumentException("Short frame");
        byte[] nonce = new byte[NONCE];
        ByteBuffer.wrap(bytes).get(nonce);
        var data = ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE, nonce)
                .doFinal(bytes, NONCE, bytes.length - NONCE));
        var run = readId(data);
        var id = readId(data);
        var expires = Instant.ofEpochMilli(data.getLong());
        if (!expires.isAfter(now) || expires.isAfter(now.plusSeconds(SECONDS + 5))) return null;
        String text = StandardCharsets.UTF_8.decode(data).toString();
        if (text.length() > CHARS) throw new IllegalArgumentException("Oversize text");
        return new Part(run, id, expires, text);
    }

    private Cipher cipher(int mode, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(context);
        return cipher;
    }

    private static void putId(ByteBuffer data, UUID id) {
        data.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }

    private static UUID readId(ByteBuffer data) {
        return new UUID(data.getLong(), data.getLong());
    }
}
