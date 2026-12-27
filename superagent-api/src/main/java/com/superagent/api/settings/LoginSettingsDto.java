package com.superagent.api.settings;

import java.util.List;
import java.util.Map;

/**
 * The company's sign-in settings (System Settings → Login Configuration). Null on a save keeps the saved value;
 * secrets ({@code accessKeyId}, {@code accessKeySecret}, {@code smsCredentials}) are write-only and never returned.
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
        Boolean ssoForced,
        Boolean mfaForced,
        List<SmsFieldDto> smsFields,
        List<SmsProviderOptionDto> smsProviderOptions,
        Map<String, String> smsCredentials,
        Boolean smsVerified) {

    /** Older callers that did not carry the forced-SSO switch. */
    public LoginSettingsDto(Boolean passwordEnabled, Boolean phoneEnabled, String smsProvider, String signName,
                            String loginTemplateCode, String accessKeyId, String accessKeySecret,
                            Boolean smsCredentialsSet, Integer codeTtlMinutes, Integer resendIntervalSeconds,
                            Integer dailyLimit) {
        this(passwordEnabled, phoneEnabled, smsProvider, signName, loginTemplateCode, accessKeyId, accessKeySecret,
                smsCredentialsSet, codeTtlMinutes, resendIntervalSeconds, dailyLimit, null, null, null, null, null, null);
    }

    public LoginSettingsDto(Boolean passwordEnabled, Boolean phoneEnabled, String smsProvider, String signName,
                            String loginTemplateCode, String accessKeyId, String accessKeySecret,
                            Boolean smsCredentialsSet, Integer codeTtlMinutes, Integer resendIntervalSeconds,
                            Integer dailyLimit, Boolean ssoForced) {
        this(passwordEnabled, phoneEnabled, smsProvider, signName, loginTemplateCode, accessKeyId, accessKeySecret,
                smsCredentialsSet, codeTtlMinutes, resendIntervalSeconds, dailyLimit, ssoForced, null, null, null, null, null);
    }

    public LoginSettingsDto(Boolean passwordEnabled, Boolean phoneEnabled, String smsProvider, String signName,
                            String loginTemplateCode, String accessKeyId, String accessKeySecret,
                            Boolean smsCredentialsSet, Integer codeTtlMinutes, Integer resendIntervalSeconds,
                            Integer dailyLimit, Boolean ssoForced, Boolean mfaForced) {
        this(passwordEnabled, phoneEnabled, smsProvider, signName, loginTemplateCode, accessKeyId, accessKeySecret,
                smsCredentialsSet, codeTtlMinutes, resendIntervalSeconds, dailyLimit, ssoForced, mfaForced, null, null, null, null);
    }
}
