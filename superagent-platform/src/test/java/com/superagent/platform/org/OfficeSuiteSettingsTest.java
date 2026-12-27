package com.superagent.platform.org;

import com.superagent.api.integration.SaveIntegrationRequest;
import com.superagent.api.org.OrgSuiteDto;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.integration.IntegrationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Choosing an office suite enables that integration and switches the organisation to auto (read-only) mode. */
class OfficeSuiteSettingsTest {

    @TempDir
    Path tmp;

    private final Map<String, String> values = new HashMap<>();
    private OrgSuiteService suite;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        ApplicationEventPublisher publisher = event -> { };
        IntegrationService integrations = new IntegrationService(
                new FakeSettings(values), new SecretCipher("", tmp.resolve("k").toString()), publisher,
                new com.superagent.platform.integration.ChannelModeService(new FakeSettings(values), publisher));
        suite = new OrgSuiteService(new FakeSettings(values), integrations);
        integrations.update("feishu", new SaveIntegrationRequest(true,
                Map.of("appId", "a", "appSecret", "s", "verificationToken", "v")), "");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void choosingASuiteEnablesItAndMakesTheOrganisationReadOnly() {
        assertThat(suite.get().provider()).isNull();
        assertThat(suite.save(new OrgSuiteDto.Save("feishu", true)).autoSync()).isTrue();
        assertThat(values).containsEntry("integration.feishu.enabled", "true").containsEntry(OrgService.SYNC_MODE, "auto")
                .containsEntry(OrgSuiteService.PROVIDER, "feishu").containsEntry(OrgSuiteService.AUTO_SYNC, "true");

        // Turning sync off keeps the source configured but hands the organisation back to manual maintenance.
        assertThat(suite.save(new OrgSuiteDto.Save("feishu", false)).autoSync()).isFalse();
        assertThat(values).containsEntry(OrgService.SYNC_MODE, "manual")
                .containsEntry(OrgSuiteService.PROVIDER, "feishu");

        assertThat(suite.save(new OrgSuiteDto.Save("", null)).provider()).isNull();
        assertThat(values).containsEntry(OrgService.SYNC_MODE, "manual").containsEntry(OrgSuiteService.AUTO_SYNC, "false");
    }

    @Test
    void choosingASuiteWithMissingCredentialsIsRefused() {
        assertThatThrownBy(() -> suite.save(new OrgSuiteDto.Save("dingtalk", true)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Office suites");
        assertThat(values.get(OrgService.SYNC_MODE)).isNull();
        assertThatThrownBy(() -> suite.save(new OrgSuiteDto.Save("slack", true)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private record FakeSettings(Map<String, String> values) implements com.superagent.core.settings.SystemSettingStore {
        @Override public Map<String, String> all() { return new HashMap<>(values); }
        @Override public void put(String key, String value) { values.put(key, value); }
    }
}
