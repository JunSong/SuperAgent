package com.superagent.core.sms;

import java.util.Map;

/** Sends one text message. Fails with {@link SmsException}; never retries, as a retry could be charged twice. */
public interface SmsSender {

    /** The logical template of the login code; the sender maps it to the provider's template id. */
    String LOGIN_CODE = "login_code";

    SmsResult send(String phone, String template, Map<String, String> variables);
}
