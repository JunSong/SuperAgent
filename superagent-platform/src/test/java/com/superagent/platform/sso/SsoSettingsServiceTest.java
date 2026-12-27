package com.superagent.platform.sso;

import com.superagent.api.integration.SaveIntegrationRequest;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.integration.ChannelModeService;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.platform.settings.LoginSettingsService;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The SSO tab of the login configuration page: the OIDC provider can only be switched on when its required fields
 * are filled, and can't be switched off as the last SSO method while only SSO sign-in is allowed.
 */
class SsoSettingsServiceTest {

    private final Map<String, String> settings = new HashMap<>();
    private final FakeStore store = new FakeStore(settings);
    private final IntegrationService integrations = new IntegrationService(store,
            new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]), "/tmp/unused"), event -> { },
            new ChannelModeService(store, event -> { }));
    private boolean wecomReady;
    private final SsoService sso = new SsoService(List.of(
            client("wecom", "企业微信", () -> wecomReady),
            client("oidc", "SSO", () -> integrations.ready(IntegrationService.OIDC))),
            null, null, null);
    private final LoginSettingsService loginSettings = new LoginSettingsService(store, null, null, null);
    private final SsoSettingsService service = new SsoSettingsService(integrations, sso, loginSettings);

    @Test
    void oidcNeedsItsRequiredFieldsBeforeItCanBeEnabledAndIsTheLastWayOutOnceOnlySsoSignInIsAllowed() {
        TenantContext.run("acme", () -> {
            // Nothing configured yet: Issuer is required before SSO can be switched on.
            assertThatThrownBy(() -> service.saveOidc(new SaveIntegrationRequest(true, Map.of()), "https://ai.acme.com"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Issuer");
            assertThat(service.get("https://ai.acme.com").methods()).extracting("provider").containsExactly("wecom", "oidc");
            assertThat(service.get("https://ai.acme.com").methods()).noneMatch(m -> m.ready());

            // Saving the settings without switching it on works; switching it on needs the secret too.
            service.saveOidc(new SaveIntegrationRequest(false,
                    Map.of("issuer", "https://idp.example.com", "clientId", "id-1")), "https://ai.acme.com");
            assertThatThrownBy(() -> service.saveOidc(new SaveIntegrationRequest(true, Map.of(
                    "issuer", "https://idp.example.com", "clientId", "id-1")), "https://ai.acme.com"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Client Secret");

            var saved = service.saveOidc(new SaveIntegrationRequest(true, Map.of(
                    "label", "Acme SSO", "issuer", "https://idp.example.com", "clientId", "id-1",
                    "clientSecret", "secret-1", "scopes", "openid email profile")), "https://ai.acme.com");
            assertThat(saved.oidc().enabled()).isTrue();
            assertThat(saved.oidc().fields()).filteredOn(f -> f.key().equals("clientSecret")).singleElement()
                    .satisfies(f -> assertThat(f.set()).isTrue());
            assertThat(saved.methods()).filteredOn(m -> m.provider().equals("oidc")).singleElement()
                    .satisfies(m -> assertThat(m.ready()).isTrue());

            // Keeping the stored secret: a blank secret doesn't lose it.
            assertThat(service.saveOidc(new SaveIntegrationRequest(true, Map.of(
                    "issuer", "https://idp.example.com", "clientId", "id-1", "clientSecret", "")),
                    "https://ai.acme.com").oidc().enabled()).isTrue();

            // Only SSO sign-in: the one ready method can't be switched off now.
            store.put("login.sso.forced", "true");
            assertThatThrownBy(() -> service.saveOidc(new SaveIntegrationRequest(false, Map.of(
                    "issuer", "https://idp.example.com", "clientId", "id-1")), "https://ai.acme.com"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("只允许 SSO 登录");

            // With another SSO method ready it may be switched off.
            wecomReady = true;
            assertThat(service.saveOidc(new SaveIntegrationRequest(false, Map.of(
                    "issuer", "https://idp.example.com", "clientId", "id-1")), "https://ai.acme.com").oidc().enabled())
                    .isFalse();
        });
    }

    private static SsoClient client(String provider, String label, java.util.function.BooleanSupplier ready) {
        return new SsoClient() {
            @Override public String provider() { return provider; }
            @Override public String label() { return label; }
            @Override public boolean ready() { return ready.getAsBoolean(); }
            @Override public String authorizeUrl(String redirectUri, String state) { return "https://idp.example/authorize"; }
            @Override public SsoIdentity exchange(String code, String redirectUri) { return null; }
        };
    }

    private record FakeStore(Map<String, String> values) implements SystemSettingStore {
        @Override public Map<String, String> all() { return new HashMap<>(values); }
        @Override public void put(String key, String value) { values.put(key, value); }
    }
}
