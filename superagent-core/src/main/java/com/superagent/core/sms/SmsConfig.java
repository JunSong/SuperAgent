package com.superagent.core.sms;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Per-company SMS configuration. The {@code credentials} map holds provider-specific keys (e.g. accessKeyId,
 * secretKey); it is never included in {@link #toString()} to avoid accidental logging.
 *
 * <p>JSON (de)serialization lives in the platform module where Jackson is available.
 */
public record SmsConfig(
        String provider,
        String signName,
        String loginTemplateCode,
        Map<String, String> credentials,
        Map<String, String> options) {

    /** Convenience accessors kept for Aliyun backward compat. */
    public String accessKeyId() { return credentials.getOrDefault("accessKeyId", ""); }
    public String accessKeySecret() { return credentials.getOrDefault("accessKeySecret", ""); }

    /**
     * A fingerprint of everything a send depends on (provider, signature, template, credentials and options): a
     * successful test send records it, and any change to the settings makes the old verification no longer match.
     */
    public String fingerprint() {
        StringBuilder sb = new StringBuilder();
        sb.append(provider).append('\n').append(signName).append('\n').append(loginTemplateCode).append('\n');
        new TreeMap<>(credentials == null ? Map.of() : credentials).forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        new TreeMap<>(options == null ? Map.of() : options).forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        return "SmsConfig[provider=" + provider + ", signName=" + signName +
                ", loginTemplateCode=" + loginTemplateCode + ", credentials=hidden]";
    }
}
