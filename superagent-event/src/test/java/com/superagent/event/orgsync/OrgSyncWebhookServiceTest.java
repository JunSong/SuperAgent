package com.superagent.event.orgsync;

import com.superagent.api.integration.SaveIntegrationRequest;
import com.superagent.core.org.OrgSyncEvent;
import com.superagent.core.org.OrgSyncEventStore;
import com.superagent.core.org.OrgSyncRun;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.integration.ChannelModeService;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.platform.org.OrgSuiteService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Directory callbacks: the provider's URL check, one sync per event id, and nothing for a suite the company doesn't use. */
class OrgSyncWebhookServiceTest {

    private final Map<String, String> settings = new HashMap<>();
    private final List<OrgSyncEvent> seen = new ArrayList<>();
    private int requested;
    private OrgSyncWebhookService service;

    @BeforeEach
    void setUp() {
        service = newService("feishu");
    }

    @Test
    void answersFeishusUrlCheckWithTheChallenge() {
        String body = "{\"type\":\"url_verification\",\"challenge\":\"abc123\",\"token\":\"t\"}";
        assertThat(service.receive("feishu", "acme", Map.of(), body)).isEqualTo("abc123");
        assertThat(requested).isZero();
    }

    @Test
    void oneSyncPerEventEvenWhenItIsDeliveredTwice() {
        String body = "{\"header\":{\"event_id\":\"e1\",\"event_type\":\"contact.user.created_v3\",\"token\":\"t\"}}";
        service.receive("feishu", "acme", Map.of(), body);
        service.receive("feishu", "acme", Map.of(), body);
        service.receive("feishu", "acme", Map.of(),
                "{\"header\":{\"event_id\":\"e2\",\"event_type\":\"contact.user.deleted_v3\",\"token\":\"t\"}}");

        assertThat(requested).isEqualTo(2);
        assertThat(seen).extracting(OrgSyncEvent::eventId).containsExactly("e1", "e2");
    }

    @Test
    void refusesACallbackWithoutTheConfiguredToken() {
        assertThat(service.receive("feishu", "acme", Map.of(),
                "{\"header\":{\"event_id\":\"e3\",\"token\":\"wrong\"}}")).isEmpty();
        assertThat(service.receive("feishu", "acme", Map.of(),
                "{\"header\":{\"event_id\":\"e4\"}}")).isEmpty();
        assertThat(requested).isZero();
        assertThat(seen).isEmpty();
    }

    @Test
    void refusesADingTalkCallbackThatIsNotSigned() {
        OrgSyncWebhookService dingtalk = newService("dingtalk");

        assertThat(dingtalk.receive("dingtalk", "acme",
                Map.of("timestamp", String.valueOf(System.currentTimeMillis())), "{}")).isEmpty();
        assertThat(dingtalk.receive("dingtalk", "acme", Map.of("signature", "x"), "{}")).isEmpty();

        assertThat(requested).isZero();
    }

    @Test
    void ignoresASuiteTheCompanyDoesNotFollow() {
        assertThat(service.receive("dingtalk", "acme", Map.of(), "{}")).isEmpty();
        assertThat(requested).isZero();
    }

    /** A service whose integration is configured the way a real company's would be, so proof checks can pass. */
    private OrgSyncWebhookService newService(String provider) {
        settings.put(OrgSuiteService.PROVIDER, provider);
        settings.put(OrgSuiteService.AUTO_SYNC, "true");
        FakeSettings store = new FakeSettings(settings);
        SecretCipher cipher = new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]), "/tmp/unused");
        IntegrationService integrations = new IntegrationService(store, cipher, event -> { },
                new ChannelModeService(store, event -> { }));
        if ("feishu".equals(provider)) {
            integrations.update("feishu", new SaveIntegrationRequest(true,
                    Map.of("appId", "a", "appSecret", "s", "verificationToken", "t")), "");
        } else if ("dingtalk".equals(provider)) {
            integrations.update("dingtalk", new SaveIntegrationRequest(true,
                    Map.of("clientId", "id", "clientSecret", "secret")), "");
        }
        OrgSuiteService suite = new OrgSuiteService(store, null);
        OrgSyncService sync = new OrgSyncService(List.of(), null, suite, null, null, null, null) {
            @Override public boolean scheduled() { return true; }
            @Override public OrgSyncRun sync() { return null; }
        };
        OrgSyncEventStore events = new OrgSyncEventStore() {
            @Override public boolean add(OrgSyncEvent event) {
                boolean already = seen.stream().anyMatch(s -> s.provider().equals(event.provider())
                        && s.eventId().equals(event.eventId()));
                if (!already) {
                    seen.add(event);
                }
                return !already;
            }
            @Override public void pruneBefore(Instant cutoff) { }
        };
        return new OrgSyncWebhookService(suite, sync, events, integrations) {
            @Override void requestSync(String companyId) { requested++; }
        };
    }

    private record FakeSettings(Map<String, String> values) implements SystemSettingStore {
        @Override public Map<String, String> all() { return new HashMap<>(values); }
        @Override public void put(String key, String value) { values.put(key, value); }
    }
}
