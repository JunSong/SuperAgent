package com.superagent.requirement;

import com.superagent.api.requirement.RequirementDtos;
import com.superagent.core.connector.ConnectorAuthMethod;
import com.superagent.core.connector.ConnectorTransport;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.core.net.EgressGuard;
import com.superagent.core.requirement.RequirementSourceConfig;
import com.superagent.core.requirement.RequirementSourceConfigStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.usage.UsageContext;
import com.superagent.platform.connector.ConnectorService;
import com.superagent.platform.provider.ModelCall;
import com.superagent.platform.settings.SettingsService;
import com.superagent.requirement.mapping.MappingException;
import com.superagent.requirement.mapping.MappingRunner;
import com.superagent.requirement.mapping.RequirementMappingAdvisor;
import com.superagent.requirement.mapping.ToolMapping;
import com.superagent.runtime.mcp.McpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Setting up the external source: discover, try on real data, confirm; until confirm the company stays built-in. */
class RequirementSourceAdminServiceTest {

    private FakeMcpServer server;
    private FakeJiraMcp fake;
    private MemConfigs configs;
    private FakeModelCall model;
    private RequirementSourceAdminService service;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        fake = new FakeJiraMcp(FakeJiraMcp.Mode.JIRA, 8); // more than the trial shows
        try {
            server = new FakeMcpServer(fake);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        ConnectorService connectors = mock(ConnectorService.class);
        when(connectors.authMethod("jira")).thenReturn(Optional.of(ConnectorAuthMethod.SHARED_AND_PERSONAL));
        when(connectors.connectorName("jira")).thenReturn(Optional.of("Jira"));
        when(connectors.specForRead("jira", "admin")).thenReturn(Optional.of(new McpServerSpec("jira",
                ConnectorTransport.HTTP, server.url(), Map.of("Authorization", "Bearer admin-token"), null, null, null)));

        configs = new MemConfigs();
        model = new FakeModelCall();
        model.answer = "```json\n" + McpRequirementSourceTest.mapping("") + "\n```";
        SettingsService settings = new SettingsService(null, null) {
            @Override
            public String agentDefaultModel() {
                return "cheap-model";
            }
        };
        McpClient client = new McpClient();
        service = new RequirementSourceAdminService(configs, connectors, client, new MappingRunner(client),
                new RequirementMappingAdvisor(model, settings));
        service.setEgress(new EgressGuard(List.of("127.0.0.1")));
    }

    @AfterEach
    void tearDown() {
        server.close();
        TenantContext.clear();
    }

    @Test
    void discoveringLeavesDeletingToolsOutAndSavesNothing() {
        RequirementDtos.Discovered found = service.discover("jira", "admin");

        ToolMapping proposed = ToolMapping.read(found.mappingJson());
        proposed.checkRequired();
        assertThat(proposed.has(ToolMapping.CREATE)).isTrue();
        assertThat(proposed.ops().values()).noneMatch(op -> "jira_delete_issue".equals(op.tool()));
        assertThat(found.excluded()).containsExactly("jira_delete_issue");
        assertThat(found.tools()).isEqualTo(6); // seven on the fake, the deleting one left out
        assertThat(configs.find()).isEmpty();

        RequirementDtos.AdminSource draft = service.save(new RequirementDtos.SourceDraft("jira", found.mappingJson()));
        assertThat(draft.state()).isEqualTo("draft");
        assertThat(configs.find().orElseThrow().configured()).isFalse(); // still the built-in source
        assertThat(configs.find().orElseThrow().builtin()).isTrue();
    }

    @Test
    void theTrialShowsTheFirstFiveAndWarnsAboutStatusesItCannotPlace() {
        String noBlocked = McpRequirementSourceTest.mapping("")
                .replace(", \"Blocked\": \"parked\"", "");

        RequirementDtos.TrialResult trial = service.trial(
                new RequirementDtos.Trial("jira", noBlocked, "PAY"), "admin");

        assertThat(trial.items()).hasSize(RequirementSourceAdminService.TRIAL_ITEMS);
        assertThat(trial.items().get(0).key()).isEqualTo("EXT-1");
        assertThat(trial.items().get(0).status()).isEqualTo("doing");
        assertThat(trial.items().get(0).priority()).isEqualTo("high");
        assertThat(trial.items().get(0).externalStatus()).isEqualTo("In Progress");
        assertThat(trial.warnings()).anyMatch(w -> w.contains("Blocked") && w.contains("待办"));
    }

    @Test
    void confirmingSwitchesTheCompanyOverWithTheToolsAsTheyAreNow() {
        RequirementDtos.AdminSource active = service.confirm(
                new RequirementDtos.Trial("jira", McpRequirementSourceTest.mapping(""), "PAY"), "admin");

        assertThat(active.state()).isEqualTo("active");
        assertThat(active.connectorName()).isEqualTo("Jira");
        assertThat(active.confirmedBy()).isEqualTo("admin");
        RequirementSourceConfig saved = configs.find().orElseThrow();
        assertThat(saved.active()).isTrue();
        ToolMapping mapping = ToolMapping.read(saved.mappingJson());
        assertThat(mapping.toolsHash()).hasSize(64).isEqualTo(fake.toolsHash());
        assertThat(service.view().state()).isEqualTo("active");
    }

    @Test
    void aMappingMayNotUseAToolThatDeletes() {
        String deleting = McpRequirementSourceTest.mapping("")
                .replace("\"create\": { \"tool\": \"jira_create\"", "\"create\": { \"tool\": \"jira_delete_issue\"");

        assertThatThrownBy(() -> service.confirm(new RequirementDtos.Trial("jira", deleting, "PAY"), "admin"))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("jira_delete_issue")
                .hasMessageContaining("不在对方的工具清单里");
        assertThat(configs.find()).isEmpty();
    }

    private static final class FakeModelCall extends ModelCall {
        String answer = "";

        FakeModelCall() {
            super(List.of(), null, null);
        }

        @Override
        public String ask(String model, String prompt, long timeoutSeconds, UsageContext paying) {
            return answer;
        }
    }

    private static final class MemConfigs implements RequirementSourceConfigStore {

        private final Map<String, RequirementSourceConfig> byCompany = new ConcurrentHashMap<>();

        @Override
        public Optional<RequirementSourceConfig> find() {
            return Optional.ofNullable(byCompany.get(TenantContext.require()));
        }

        @Override
        public void save(RequirementSourceConfig config) {
            byCompany.put(TenantContext.require(), config);
        }
    }
}
