package com.superagent.platform.settings;

import com.superagent.api.settings.RequirementSettingsDto;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.connector.ConnectorService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RequirementSettingsServiceTest {

    private static final class InMemoryStore implements SystemSettingStore {
        private final Map<String, String> rows = new LinkedHashMap<>();
        @Override public Map<String, String> all() { return new LinkedHashMap<>(rows); }
        @Override public void put(String key, String value) { rows.put(key, value == null ? "" : value); }
    }

    private final InMemoryStore store = new InMemoryStore();
    private final ConnectorService connectors = mock(ConnectorService.class);
    private final RequirementSettingsService service;

    RequirementSettingsServiceTest() {
        when(connectors.connectorName("jira-cloud-default")).thenReturn(Optional.of("Jira Cloud"));
        when(connectors.connectorName("confluence")).thenReturn(Optional.of("Confluence"));
        service = new RequirementSettingsService(store, connectors);
    }

    @Test
    void builtInByDefault() {
        assertThat(service.get().mode()).isEqualTo("builtin");
        assertThat(service.get().connectorId()).isNull();
        assertThat(service.external()).isFalse();
    }

    @Test
    void switchingToExternalRequiresAJiraOrConfluenceConnector() {
        RequirementSettingsDto saved = service.update("admin",
                new RequirementSettingsDto("external", "jira-cloud-default", null));
        assertThat(saved.mode()).isEqualTo("external");
        assertThat(saved.connectorId()).isEqualTo("jira-cloud-default");
        assertThat(saved.connectorName()).isEqualTo("Jira Cloud");
        assertThat(service.external()).isTrue();

        assertThatThrownBy(() -> service.update("admin", new RequirementSettingsDto("external", null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("请选择");
        assertThatThrownBy(() -> service.update("admin", new RequirementSettingsDto("external", "gitee", null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Jira 和 Confluence");
        assertThatThrownBy(() -> service.update("admin", new RequirementSettingsDto("external", "jira-cloud-gone", null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不在了");
        assertThatThrownBy(() -> service.update("admin", new RequirementSettingsDto("both", null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        // A refused save changes nothing.
        assertThat(service.get().connectorId()).isEqualTo("jira-cloud-default");
    }

    @Test
    void switchingBackToBuiltInClearsTheConnector() {
        service.update("admin", new RequirementSettingsDto("external", "confluence", null));
        RequirementSettingsDto saved = service.update("admin", new RequirementSettingsDto("builtin", "confluence", null));
        assertThat(saved.mode()).isEqualTo("builtin");
        assertThat(saved.connectorId()).isNull();
        assertThat(service.external()).isFalse();
    }
}
