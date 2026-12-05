package com.superagent.platform.settings;

import com.superagent.api.settings.LoginSettingsDto;
import com.superagent.core.connector.ConnectorCredential;
import com.superagent.core.connector.ConnectorCredentialStore;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.verification.LoginConfigLog;
import com.superagent.core.verification.LoginConfigLogStore;
import com.superagent.platform.sms.SmsService;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoginSettingsServiceTest {

    @Test
    void defaultsIsolationAuditLogAndRejectsBothDisabled() {
        Map<String, Map<String, String>> settingsByCompany = new HashMap<>();
        SystemSettingStore settingStore = new SystemSettingStore() {
            @Override
            public Map<String, String> all() {
                return Map.copyOf(settingsByCompany.computeIfAbsent(TenantContext.require(), k -> new HashMap<>()));
            }

            @Override
            public void put(String key, String value) {
                Map<String, String> m = settingsByCompany.computeIfAbsent(TenantContext.require(), k -> new HashMap<>());
                if (value == null) m.remove(key); else m.put(key, value);
            }
        };

        Map<String, ConnectorCredential> credsByCompany = new HashMap<>();
        ConnectorCredentialStore credStore = new ConnectorCredentialStore() {
            @Override
            public Optional<ConnectorCredential> find(String connectorId, String owner) {
                return Optional.ofNullable(credsByCompany.get(TenantContext.require() + ":" + connectorId + ":" + owner));
            }

            @Override
            public List<ConnectorCredential> list(String connectorId) {
                return List.of();
            }

            @Override
            public ConnectorCredential save(ConnectorCredential credential) {
                credsByCompany.put(TenantContext.require() + ":" + credential.connectorId() + ":" + credential.owner(), credential);
                return credential;
            }

            @Override
            public void delete(String connectorId, String owner) {
                credsByCompany.remove(TenantContext.require() + ":" + connectorId + ":" + owner);
            }

            @Override
            public void deleteAll(String connectorId) {
            }
        };

        Map<String, List<com.superagent.core.settings.SettingsChangeLog>> logsByCompany = new HashMap<>();
        SettingsChangeLogService logService = new SettingsChangeLogService(
                new com.superagent.core.settings.SettingsChangeLogStore() {
            @Override
            public void append(com.superagent.core.settings.SettingsChangeLog entry) {
                logsByCompany.computeIfAbsent(TenantContext.require(), k -> new ArrayList<>()).add(0, entry);
            }

            @Override
            public List<com.superagent.core.settings.SettingsChangeLog> listRecent(String area, int limit) {
                return logsByCompany.getOrDefault(TenantContext.require(), List.of()).stream()
                        .filter(e -> area == null || area.equals(e.area())).limit(limit).toList();
            }
        });

        String testKey = Base64.getEncoder().encodeToString(new byte[32]);
        SmsService smsService = new SmsService(credStore, new SecretCipher(testKey, "unused"));
        LoginSettingsService service = new LoginSettingsService(settingStore, smsService, logService);

        TenantContext.run("acme", () -> {
            LoginSettingsDto def = service.get();
            assertThat(def.passwordEnabled()).isTrue();
            assertThat(def.phoneEnabled()).isFalse();
            assertThat(def.smsProvider()).isEqualTo("aliyun");
            assertThat(def.codeTtlMinutes()).isEqualTo(5);
            assertThat(def.resendIntervalSeconds()).isEqualTo(60);
            assertThat(def.dailyLimit()).isEqualTo(10);

            assertThatThrownBy(() -> service.update(new LoginSettingsDto(
                    false, false, null, null, null, null, null, null, null, null, null, null), "alice"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不能同时关闭");

            LoginSettingsDto updated = service.update(new LoginSettingsDto(
                    true, true, "aliyun", "AcmeSign", "SMS_999", "AK_1", "SK_1", null, 10, 90, 15, null), "alice");
            assertThat(updated.phoneEnabled()).isTrue();
            assertThat(updated.signName()).isEqualTo("AcmeSign");
            assertThat(updated.loginTemplateCode()).isEqualTo("SMS_999");
            assertThat(updated.smsCredentialsSet()).isTrue();
            assertThat(updated.accessKeyId()).isNull();
            assertThat(updated.accessKeySecret()).isNull();
            assertThat(service.codeTtl()).isEqualTo(Duration.ofMinutes(10));
            assertThat(service.resendInterval()).isEqualTo(Duration.ofSeconds(90));
            assertThat(service.dailyLimit()).isEqualTo(15);
            assertThat(updated.logs()).extracting(LoginSettingsDto.LogEntry::field)
                    .contains("phoneEnabled", "signName", "loginTemplateCode", "codeTtlMinutes", "resendIntervalSeconds", "dailyLimit");
            assertThat(updated.logs()).filteredOn(l -> "phoneEnabled".equals(l.field())).first()
                    .satisfies(l -> {
                        assertThat(l.oldValue()).isEqualTo("false");
                        assertThat(l.newValue()).isEqualTo("true");
                        assertThat(l.actor()).isEqualTo("alice");
                    });
        });

        TenantContext.run("other", () -> {
            LoginSettingsDto other = service.get();
            assertThat(other.phoneEnabled()).isFalse();
            assertThat(other.signName()).isEmpty();
            assertThat(other.logs()).isEmpty();
        });
    }
}
