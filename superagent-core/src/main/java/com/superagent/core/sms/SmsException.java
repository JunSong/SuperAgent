package com.superagent.core.sms;

/** A send that failed, with a reason an admin can read. The message never carries credentials. */
public class SmsException extends RuntimeException {

    public enum Reason {
        CREDENTIAL("短信服务商凭据错误，请检查 AccessKey"),
        SIGN_NOT_APPROVED("短信签名未审核通过"),
        TEMPLATE_NOT_APPROVED("短信模板未审核通过"),
        PHONE_FORMAT("手机号格式错误"),
        RATE_LIMITED("短信发送过于频繁，已被服务商限流"),
        INSUFFICIENT_BALANCE("短信服务商账户余额不足"),
        NETWORK("无法连接短信服务商"),
        NOT_CONFIGURED("公司尚未配置短信服务商"),
        UNKNOWN("短信发送失败");

        private final String text;

        Reason(String text) {
            this.text = text;
        }

        public String text() {
            return text;
        }
    }

    private final Reason reason;

    public SmsException(Reason reason, String detail) {
        super(detail == null || detail.isBlank() ? reason.text() : reason.text() + "：" + detail);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
