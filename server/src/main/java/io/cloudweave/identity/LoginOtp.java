package io.cloudweave.identity;

import io.cloudweave.common.Fault;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** RFC 6238 with the SHA-1 / 6 digit / 30 second authenticator profile. */
final class LoginOtp {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;

    LoginOtp(byte[] bytes) {
        if (bytes.length != 32)
            throw new IllegalArgumentException("CW_MFA_KEY must encode exactly 32 bytes");
        key = new SecretKeySpec(bytes, "AES");
    }

    byte[] generate() {
        byte[] bytes = new byte[20];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    static String base32(byte[] bytes) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        StringBuilder output = new StringBuilder();
        int bits = 0, carry = 0;
        for (byte b : bytes) {
            carry = (carry << 8) | (b & 255);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                output.append(alphabet.charAt((carry >> bits) & 31));
            }
        }
        if (bits > 0) output.append(alphabet.charAt((carry << (5 - bits)) & 31));
        return output.toString();
    }

    String seal(String name, byte[] secret) {
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        byte[] cipher = crypt(Cipher.ENCRYPT_MODE, name, iv, secret);
        return Base64.getEncoder()
                .encodeToString(
                        ByteBuffer.allocate(iv.length + cipher.length).put(iv).put(cipher).array());
    }

    private byte[] crypt(int mode, String name, byte[] iv, byte[] data) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new Fault(503, "MFA_KEY", "无法读取验证配置，请联系部署人员");
        }
    }

    static String code(byte[] seed, long step) {
        try {
            var mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(seed, "HmacSHA1"));
            byte[] bytes = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
            int truncated =
                    ByteBuffer.wrap(bytes, bytes[bytes.length - 1] & 15, 4).getInt() & 0x7fffffff;
            return String.format(Locale.ROOT, "%06d", truncated % 1000000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    long check(String name, String encrypted, String given, Long last, long epochSeconds) {
        if (given == null || !given.matches("[0-9]{6}")) throw required();
        byte[] packet = Base64.getDecoder().decode(encrypted);
        byte[] secret =
                crypt(
                        Cipher.DECRYPT_MODE,
                        name,
                        Arrays.copyOf(packet, 12),
                        Arrays.copyOfRange(packet, 12, packet.length));
        long tick = epochSeconds / 30;
        for (long step = tick - 1; step <= tick + 1; step++) {
            if ((last == null || step > last)
                    && MessageDigest.isEqual(
                            code(secret, step).getBytes(StandardCharsets.US_ASCII),
                            given.getBytes(StandardCharsets.US_ASCII))) return step;
        }
        throw required();
    }

    private Fault required() {
        return new Fault(401, "MFA_REQUIRED", "请输入尚未使用的动态验证码，刚完成绑定时请等待下一组验证码");
    }
}
