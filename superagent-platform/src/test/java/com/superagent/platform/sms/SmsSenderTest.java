package com.superagent.platform.sms;

import com.superagent.core.connector.ConnectorCredential;
import com.superagent.core.connector.ConnectorCredentialStore;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.sms.SmsConfig;
import com.superagent.core.sms.SmsException;
import com.superagent.core.sms.SmsException.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SmsSenderTest {

    private static final SmsConfig CONFIG = new SmsConfig("AK-ID-123", "SECRET-xyz", "签名", "SMS_1");

    private static AliyunSmsSender sender(AliyunSmsSender.Transport t) {
        return new AliyunSmsSender(CONFIG, "http://fake/", t);
    }

    @Test
    void sendsAndMapsEachProviderErrorToItsReason() {
        assertThat(sender(uri -> "{\"Code\":\"OK\",\"BizId\":\"b1\"}").send("+8613800138000", "SMS_1", Map.of("code", "123456")).messageId())
                .isEqualTo("b1");
        Map<String, Reason> expected = Map.of(
                "InvalidAccessKeyId.NotFound", Reason.CREDENTIAL, "isv.SMS_SIGNATURE_ILLEGAL", Reason.SIGN_NOT_APPROVED,
                "isv.SMS_TEMPLATE_ILLEGAL", Reason.TEMPLATE_NOT_APPROVED, "isv.MOBILE_NUMBER_ILLEGAL", Reason.PHONE_FORMAT,
                "isv.BUSINESS_LIMIT_CONTROL", Reason.RATE_LIMITED, "isv.AMOUNT_NOT_ENOUGH", Reason.INSUFFICIENT_BALANCE);
        expected.forEach((code, reason) -> assertThatThrownBy(() ->
                sender(uri -> "{\"Code\":\"" + code + "\",\"Message\":\"m\"}").send("+8613800138000", "SMS_1", Map.of()))
                .isInstanceOfSatisfying(SmsException.class, e -> assertThat(e.reason()).isEqualTo(reason)));
    }

    @Test
    void networkFailureKeepsTheSignedUrlOutOfTheError() {
        assertThatThrownBy(() -> sender(uri -> {
            throw new IOException("connect failed " + uri);
        }).send("+8613800138000", "SMS_1", Map.of()))
                .isInstanceOfSatisfying(SmsException.class, e -> {
                    assertThat(e.reason()).isEqualTo(Reason.NETWORK);
                    assertThat(e.getMessage()).doesNotContain("AK-ID-123").doesNotContain("SECRET-xyz");
                    assertThat(e.getCause()).isNull();
                });
        assertThat(CONFIG.toString()).doesNotContain("SECRET-xyz").doesNotContain("AK-ID-123");
    }

    @Test
    void configIsStoredEncryptedPerCompanyAndLoginTemplateIsResolved(@TempDir Path dir) {
        Map<String, ConnectorCredential> rows = new HashMap<>();
        ConnectorCredentialStore store = new ConnectorCredentialStore() {
            public Optional<ConnectorCredential> find(String c, String o) { return Optional.ofNullable(rows.get(c + o)); }
            public List<ConnectorCredential> list(String c) { return List.of(); }
            public ConnectorCredential save(ConnectorCredential x) { rows.put(x.connectorId() + x.owner(), x); return x; }
            public void delete(String c, String o) { }
            public void deleteAll(String c) { }
        };
        String[] used = new String[1];
        SmsService service = new SmsService(store, new SecretCipher(null, dir.resolve("key").toString()),
                cfg -> (phone, template, vars) -> { used[0] = template; return new com.superagent.core.sms.SmsResult("x"); });
        assertThatThrownBy(() -> service.send("+8613800138000", "login_code", Map.of()))
                .isInstanceOfSatisfying(SmsException.class, e -> assertThat(e.reason()).isEqualTo(Reason.NOT_CONFIGURED));
        service.save(CONFIG);
        assertThat(rows.get("sms").secretCipher()).doesNotContain("SECRET-xyz");
        service.send("+8613800138000", "login_code", Map.of());
        assertThat(used[0]).isEqualTo("SMS_1");
    }
}
