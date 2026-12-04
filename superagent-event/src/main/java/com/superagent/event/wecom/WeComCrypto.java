package com.superagent.event.wecom;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * WeCom's callback scheme, unlike Feishu's JSON: a SHA-1 signature over token, timestamp, nonce and the ciphertext,
 * and the message itself in AES-CBC with a key built from the 43-character EncodingAESKey. The plaintext carries the
 * receiving company (corp id) at its end, so a message meant for another company is refused here.
 */
final class WeComCrypto {

    private final String token;
    private final byte[] key;
    private final String corpId;

    WeComCrypto(String token, String encodingAesKey, String corpId) {
        this.token = token == null ? "" : token;
        String aes = encodingAesKey == null ? "" : encodingAesKey.strip();
        this.key = Base64.getDecoder().decode(aes + "=");
        if (key.length != 32) {
            throw new IllegalArgumentException("EncodingAESKey 必须是 43 位");
        }
        this.corpId = corpId;
    }

    /** WeCom's {@code msg_signature}: sha1 of the token, timestamp, nonce and ciphertext, sorted and joined. */
    String signature(String timestamp, String nonce, String encrypt) {
        String[] parts = {token, nullToEmpty(timestamp), nullToEmpty(nonce), nullToEmpty(encrypt)};
        Arrays.sort(parts);
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(sha1.digest(String.join("", parts).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    boolean valid(String signature, String timestamp, String nonce, String encrypt) {
        return signature != null && MessageDigest.isEqual(signature.getBytes(StandardCharsets.UTF_8),
                signature(timestamp, nonce, encrypt).getBytes(StandardCharsets.UTF_8));
    }

    /** The plaintext, or null when it can't be read or wasn't meant for this corp. */
    String decrypt(String encrypted) {
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new IvParameterSpec(Arrays.copyOfRange(key, 0, 16)));
            byte[] plain = cipher.doFinal(Base64.getDecoder().decode(encrypted));
            int pad = plain[plain.length - 1] & 0xFF;
            if (pad < 1 || pad > 32 || pad > plain.length) {
                return null;
            }
            byte[] data = Arrays.copyOfRange(plain, 0, plain.length - pad);
            if (data.length < 20) {
                return null;
            }
            int len = ((data[16] & 0xFF) << 24) | ((data[17] & 0xFF) << 16) | ((data[18] & 0xFF) << 8) | (data[19] & 0xFF);
            if (len < 0 || 20 + len > data.length) {
                return null;
            }
            String message = new String(data, 20, len, StandardCharsets.UTF_8);
            String receive = new String(data, 20 + len, data.length - 20 - len, StandardCharsets.UTF_8);
            if (corpId != null && !corpId.isBlank() && !corpId.equals(receive)) {
                return null; // encrypted for another company
            }
            return message;
        } catch (RuntimeException | java.security.GeneralSecurityException e) {
            return null;
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
