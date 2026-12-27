package com.superagent.core.verification;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

/**
 * Keys and defaults for a company's sign-in configuration, stored in {@link com.superagent.core.settings.SystemSettingStore}.
 */
public final class LoginSettings {

    public static final String PASSWORD_ENABLED = "login.password.enabled";
    public static final String PHONE_ENABLED = "login.phone.enabled";
    public static final String SMS_PROVIDER = "login.sms.provider";
    public static final String CODE_TTL_MINUTES = "login.code.ttl-minutes";
    public static final String RESEND_INTERVAL_SECONDS = "login.code.resend-seconds";
    public static final String DAILY_LIMIT = "login.code.daily-limit";
    /** When on, password and phone sign-in are refused for everyone: only SSO gets in. */
    public static final String SSO_FORCED = "login.sso.forced";
    /** When on, a person without a second factor must set one up at their next sign-in. */
    public static final String MFA_FORCED = "login.mfa.forced";
    /** Fingerprint of the SMS configuration a test message last went through (see SmsConfig#fingerprint). */
    public static final String SMS_VERIFIED = "login.sms.verified";

    public static final boolean DEFAULT_PASSWORD_ENABLED = true;
    public static final boolean DEFAULT_PHONE_ENABLED = false;
    public static final String DEFAULT_SMS_PROVIDER = "aliyun";
    public static final int DEFAULT_CODE_TTL_MINUTES = 5;
    public static final int DEFAULT_RESEND_INTERVAL_SECONDS = 60;
    public static final int DEFAULT_DAILY_LIMIT = 10;
    public static final boolean DEFAULT_SSO_FORCED = false;
    public static final boolean DEFAULT_MFA_FORCED = false;

    private LoginSettings() {
    }

    public static boolean passwordEnabled(Map<String, String> all) {
        return bool(all, PASSWORD_ENABLED, DEFAULT_PASSWORD_ENABLED);
    }

    public static boolean phoneEnabled(Map<String, String> all) {
        return bool(all, PHONE_ENABLED, DEFAULT_PHONE_ENABLED);
    }

    public static boolean ssoForced(Map<String, String> all) {
        return bool(all, SSO_FORCED, DEFAULT_SSO_FORCED);
    }

    public static boolean mfaForced(Map<String, String> all) {
        return bool(all, MFA_FORCED, DEFAULT_MFA_FORCED);
    }

    public static String smsProvider(Map<String, String> all) {
        String raw = all == null ? null : all.get(SMS_PROVIDER);
        return raw == null || raw.isBlank() ? DEFAULT_SMS_PROVIDER : raw.strip();
    }

    public static int codeTtlMinutes(Map<String, String> all) {
        return number(all, CODE_TTL_MINUTES, DEFAULT_CODE_TTL_MINUTES, 1, 60);
    }

    public static int resendIntervalSeconds(Map<String, String> all) {
        return number(all, RESEND_INTERVAL_SECONDS, DEFAULT_RESEND_INTERVAL_SECONDS, 10, 600);
    }

    public static int dailyLimit(Map<String, String> all) {
        return number(all, DAILY_LIMIT, DEFAULT_DAILY_LIMIT, 1, 100);
    }

    public static Duration codeTtl(Map<String, String> all) {
        return Duration.ofMinutes(codeTtlMinutes(all));
    }

    public static Duration resendInterval(Map<String, String> all) {
        return Duration.ofSeconds(resendIntervalSeconds(all));
    }

    public static int checkCodeTtlMinutes(int minutes) {
        if (minutes < 1 || minutes > 60) {
            throw new IllegalArgumentException("验证码有效期要在 1 到 60 分钟之间");
        }
        return minutes;
    }

    public static int checkResendIntervalSeconds(int seconds) {
        if (seconds < 10 || seconds > 600) {
            throw new IllegalArgumentException("重发间隔要在 10 到 600 秒之间");
        }
        return seconds;
    }

    public static int checkDailyLimit(int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("单号码每日上限要在 1 到 100 条之间");
        }
        return limit;
    }

    public static String checkSmsProvider(String provider, Set<String> validIds) {
        String v = provider == null || provider.isBlank() ? DEFAULT_SMS_PROVIDER : provider.strip().toLowerCase();
        if (!validIds.contains(v)) {
            throw new IllegalArgumentException("不支持的短信服务商：" + provider);
        }
        return v;
    }

    /** @deprecated Use {@link #checkSmsProvider(String, Set)} with the registry's provider IDs. */
    @Deprecated
    public static String checkSmsProvider(String provider) {
        String v = provider == null || provider.isBlank() ? DEFAULT_SMS_PROVIDER : provider.strip().toLowerCase();
        if (!DEFAULT_SMS_PROVIDER.equals(v)) {
            throw new IllegalArgumentException("不支持的短信服务商：" + provider);
        }
        return v;
    }

    private static boolean bool(Map<String, String> all, String key, boolean fallback) {
        String raw = all == null ? null : all.get(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return Boolean.parseBoolean(raw.strip());
    }

    private static int number(Map<String, String> all, String key, int fallback, int min, int max) {
        String raw = all == null ? null : all.get(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int n = Integer.parseInt(raw.strip());
            return n >= min && n <= max ? n : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
