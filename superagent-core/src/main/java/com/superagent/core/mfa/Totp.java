package com.superagent.core.mfa;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;

/** RFC 6238 time-based codes (SHA-1, 30-second steps, six digits), the format authenticator apps use. */
public final class Totp {

    static final int STEP_SECONDS = 30;
    static final int DIGITS = 6;
    private static final int SECRET_BYTES = 20;

    private Totp() {
    }

    public static String newSecret() {
        byte[] bytes = new byte[SECRET_BYTES];
        new SecureRandom().nextBytes(bytes);
        return Base32.encode(bytes);
    }

    public static String code(String secretBase32, long counter) {
        return code(secretBase32, counter, DIGITS);
    }

    static String code(String secretBase32, long counter, int digits) {
        byte[] key = Base32.decode(secretBase32);
        byte[] data = ByteBuffer.allocate(8).putLong(counter).array();
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(data);
            int offset = hash[hash.length - 1] & 0x0f;
            int binary = ((hash[offset] & 0x7f) << 24)
                    | ((hash[offset + 1] & 0xff) << 16)
                    | ((hash[offset + 2] & 0xff) << 8)
                    | (hash[offset + 3] & 0xff);
            int otp = binary % (int) Math.pow(10, digits);
            return String.format("%0" + digits + "d", otp);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA1 is always available", e);
        }
    }

    /**
     * The step a code belongs to, or -1 when it isn't a current one. Returning the step lets the caller remember it and
     * refuse to accept the same code twice.
     */
    public static long matchedCounter(String secretBase32, String code, Instant now) {
        if (code == null) {
            return -1;
        }
        String candidate = code.replaceAll("\\s", "");
        if (!candidate.matches("\\d{6}")) {
            return -1;
        }
        long counter = now.getEpochSecond() / STEP_SECONDS;
        for (long step = counter - 1; step <= counter + 1; step++) {
            if (MessageDigest.isEqual(candidate.getBytes(StandardCharsets.UTF_8),
                    code(secretBase32, step).getBytes(StandardCharsets.UTF_8))) {
                return step;
            }
        }
        return -1;
    }

    /** Accepts the current step and its neighbours, so a slightly slow clock still works. */
    public static boolean verify(String secretBase32, String code, Instant now) {
        return matchedCounter(secretBase32, code, now) >= 0;
    }

    public static String otpauthUri(String issuer, String account, String secretBase32) {
        return otpauthUri(issuer, account, secretBase32, null);
    }

    public static String otpauthUri(String issuer, String account, String secretBase32, String imageUrl) {
        String uri = "otpauth://totp/" + URLEncoder.encode(issuer + ":" + account, StandardCharsets.UTF_8)
                + "?secret=" + secretBase32 + "&issuer=" + URLEncoder.encode(issuer, StandardCharsets.UTF_8)
                + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + STEP_SECONDS;
        return imageUrl == null || imageUrl.isBlank()
                ? uri
                : uri + "&image=" + URLEncoder.encode(imageUrl.strip(), StandardCharsets.UTF_8);
    }
}
