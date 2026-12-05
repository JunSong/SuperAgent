package com.superagent.api.settings;

import java.time.Instant;
import java.util.List;

/**
 * The company's sign-in settings (System Settings → Login Configuration). Null on a save keeps the saved value;
 * secrets ({@code accessKeyId}, {@code accessKeySecret}) are write-only and never returned.
 */
public record LoginSettingsDto(
        Boolean passwordEnabled,
        Boolean phoneEnabled,
        String smsProvider,
        String signName,
        String loginTemplateCode,
        String accessKeyId,
        String accessKeySecret,
        Boolean smsCredentialsSet,
        Integer codeTtlMinutes,
        Integer resendIntervalSeconds,
        Integer dailyLimit,
        List<LogEntry> logs) {

    public record LogEntry(
            String id,
            String actor,
            String field,
            String oldValue,
            String newValue,
            Instant changedAt) {
    }
}
