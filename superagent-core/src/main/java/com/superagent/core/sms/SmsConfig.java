package com.superagent.core.sms;

/** A company's SMS account. The secret stays out of {@link #toString()} so logging the record is safe. */
public record SmsConfig(String accessKeyId, String accessKeySecret, String signName, String loginTemplateCode) {

    @Override
    public String toString() {
        return "SmsConfig[signName=" + signName + ", loginTemplateCode=" + loginTemplateCode + ", credentials=hidden]";
    }
}
