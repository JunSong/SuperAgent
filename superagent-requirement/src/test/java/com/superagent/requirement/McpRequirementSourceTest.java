package com.superagent.requirement;

import com.superagent.core.connector.ConnectorAuthMethod;
import com.superagent.core.connector.ConnectorTransport;
import com.superagent.core.connector.McpServerSpec;
import com.superagent.core.net.EgressGuard;
import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementOrigin;
import com.superagent.core.requirement.RequirementPriority;
import com.superagent.core.requirement.RequirementSource;
import com.superagent.core.requirement.RequirementSourceConfig;
import com.superagent.core.requirement.RequirementSourceConfigStore;
import com.superagent.core.requirement.RequirementStatus;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.connector.ConnectorService;
import com.superagent.requirement.mapping.MappingException;
import com.superagent.requirement.mapping.MappingRunner;
import com.superagent.runtime.mcp.McpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An external requirement source over MCP, against a fake Jira that really speaks the protocol: what it reads and
 * caches, whose token a read and a write use, what it does when the far side is down or its tools change.
 */
class McpRequirementSourceTest {

    private static final String CONNECTOR = "jira";
    private static final RequirementSource.SourceBinding BINDING =
            new RequirementSource.SourceBinding("p1", "PAY", "Payments", "ada");

    private final List<FakeMcpServer> servers = new ArrayList<>();

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
    }

    @AfterEach
    void tearDown() {
        servers.forEach(FakeMcpServer::close);
        TenantContext.clear();
    }

    @Test
    void readsTheBoardFromTheFakeAndKeepsItForAWholeThirtySeconds() {
        World w = jiraWorld(FakeJiraMcp.Mode.JIRA, 3);

        RequirementSource.Listing first = w.source.list(BINDING);

        assertThat(first.stale()).isFalse();
        assertThat(first.requirements()).hasSize(3);
        Requirement ext1 = first.requirements().get(0);
        assertThat(ext1.key()).isEqualTo("EXT-1");
        assertThat(ext1.title()).isEqualTo("登录失败的提示不清楚");
        assertThat(ext1.status()).isEqualTo(RequirementStatus.DOING);
        assertThat(ext1.priority()).isEqualTo(RequirementPriority.HIGH);
        assertThat(ext1.source()).isEqualTo(RequirementSourceConfig.MCP);
        assertThat(ext1.origin()).isEqualTo(RequirementOrigin.EXTERNAL);
        assertThat(first.requirements().get(2).status()).isEqualTo(RequirementStatus.PARKED); // Blocked
        assertThat(searchCalls(w.fake)).isEqualTo(1);

        assertThat(w.source.list(BINDING).requirements()).hasSize(3);
        assertThat(searchCalls(w.fake)).isEqualTo(1); // the second read within 30s is the cached answer
    }

    @Test
    void aWriteUsesTheViewersOwnTokenAndMakesEveryViewersBoardOld() {
        World w = jiraWorld(FakeJiraMcp.Mode.JIRA, 3);
        w.authorize("ada", "ada-token");
        w.authorize("bob", "company-token"); // what the company credential hands the fake
        assertThat(w.source.list(BINDING).requirements()).hasSize(3);

        Requirement created = w.source.create(BINDING, new RequirementSource.Draft("新需求", "描述",
                RequirementPriority.HIGH, RequirementOrigin.EXTERNAL, true, null, null));

        assertThat(created.key()).isEqualTo("EXT-9");
        assertThat(created.title()).isEqualTo("从 SuperAgent 新建的需求");
        assertThat(w.fake.calls).contains("jira_create", "jira_get");
        int createAt = w.fake.calls.indexOf("jira_create");
        assertThat(w.fake.authorizations.get(createAt)).isEqualTo("Bearer ada-token");

        w.source.list(BINDING); // a write invalidated the board, so this asks again
        assertThat(searchCalls(w.fake)).isEqualTo(2);
    }

    @Test
    void readsFallBackToTheCompanyTokenWhileAWriteOnlyUsesThePersonsOwn() {
        World w = jiraWorld(FakeJiraMcp.Mode.JIRA, 3);
        w.companyOnly("bob");
        when(w.connectors.specForRead(eq(CONNECTOR), eq("carol"))).thenReturn(Optional.empty());

        RequirementSource.SourceBinding bobs = BINDING.withViewer("bob");
        assertThat(w.source.list(bobs).requirements()).hasSize(3);
        assertThat(w.fake.authorizations).contains("Bearer company-token");

        assertThatThrownBy(() -> w.source.create(bobs, new RequirementSource.Draft("新需求", null,
                RequirementPriority.NORMAL, RequirementOrigin.EXTERNAL, true, null, null)))
                .isInstanceOf(RequirementForbiddenException.class)
                .hasMessageContaining("请先授权 Jira，授权后就能继续");
        assertThat(w.fake.calls).doesNotContain("jira_create");

        assertThatThrownBy(() -> w.source.list(BINDING.withViewer("carol")))
                .isInstanceOf(RequirementForbiddenException.class)
                .hasMessageContaining("请先授权 Jira");
    }

    @Test
    void whenTheSourceCannotBeReachedTheLastBoardIsShownWithANote() throws Exception {
        World w = jiraWorld(FakeJiraMcp.Mode.JIRA, 3);
        assertThat(w.source.list(BINDING).requirements()).hasSize(3);
        ageBoardCache(w.source); // the cache lives 30s: age it instead of sleeping
        w.pointReadsAt(w.server.deadUrl());

        RequirementSource.Listing listing = w.source.list(BINDING);

        assertThat(listing.stale()).isTrue();
        assertThat(listing.requirements()).hasSize(3);
        assertThat(listing.note()).contains("来源暂时连不上");
    }

    @Test
    void aCallRejectedForItsArgumentsAlsoNeedsReview() throws Exception {
        World w = jiraWorld(FakeJiraMcp.Mode.JIRA, 3);
        assertThat(w.source.list(BINDING).requirements()).hasSize(3);
        ageBoardCache(w.source);
        w.fake.mode = FakeJiraMcp.Mode.ARGS_REJECTED;

        RequirementSource.Listing listing = w.source.list(BINDING);

        assertThat(listing.stale()).isTrue();
        assertThat(listing.requirements()).hasSize(3);
        assertThat(listing.note()).contains("需求来源需要重新确认");
        assertThat(w.configs.find().orElseThrow().state()).isEqualTo(RequirementSourceConfig.State.NEEDS_REVIEW);
        assertThat(w.events).hasSize(1);
    }

    @Test
    void aChangedToolShapeNeedsReviewAndIsFlaggedOnce() {
        World w = jiraWorld(FakeJiraMcp.Mode.CHANGED, 3, new FakeJiraMcp(FakeJiraMcp.Mode.JIRA).toolsHash());

        assertThatThrownBy(() -> w.source.list(BINDING))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("需求来源需要重新确认");
        assertThat(w.configs.find().orElseThrow().state()).isEqualTo(RequirementSourceConfig.State.NEEDS_REVIEW);
        assertThat(w.events).hasSize(1);

        assertThatThrownBy(() -> w.source.list(BINDING)).isInstanceOf(MappingException.class);
        assertThat(w.events).hasSize(1); // the administrators hear about it once

        assertThatThrownBy(() -> w.source.create(BINDING, new RequirementSource.Draft("新需求", null,
                RequirementPriority.NORMAL, RequirementOrigin.EXTERNAL, true, null, null)))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("需求来源需要重新确认，暂时不能写");
    }

    @Test
    void aToolTheMappingNeedsGoingAwayAndProseAnswersBothDisableTheSource() {
        World missing = jiraWorld(FakeJiraMcp.Mode.DROP_GET, 3);
        assertThatThrownBy(() -> missing.source.list(BINDING))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("jira_get 不在对方的工具清单里了");

        World prose = jiraWorld(FakeJiraMcp.Mode.PROSE, 3);
        assertThatThrownBy(() -> prose.source.list(BINDING))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("不是结构化数据");

        assertThat(missing.configs.find().orElseThrow().state())
                .isEqualTo(RequirementSourceConfig.State.NEEDS_REVIEW);
    }

    @Test
    void theOtherSidesProjectsComeFromItsOwnTool() {
        World w = jiraWorld(FakeJiraMcp.Mode.JIRA, 3);

        List<MappingRunner.ExternalProject> projects = w.source.externalProjects("ada");

        assertThat(projects).extracting(MappingRunner.ExternalProject::key).containsExactlyInAnyOrder("PAY", "OPS");
        assertThat(projects).extracting(MappingRunner.ExternalProject::name)
                .containsExactlyInAnyOrder("Payments", "Operations");
    }

    @Test
    void anotherCompanyHasNoConfigurationAndSharesNoCache() {
        World w = jiraWorld(FakeJiraMcp.Mode.JIRA, 3);
        assertThat(w.source.list(BINDING).requirements()).hasSize(3);

        TenantContext.run("other", () -> {
            assertThat(w.configs.find()).isEmpty();
            assertThatThrownBy(() -> w.source.list(new RequirementSource.SourceBinding("p1", "PAY", "Payments", "ada")))
                    .isInstanceOf(MappingException.class)
                    .hasMessageContaining("公司还没配置外部需求来源");
        });
        assertThat(w.source.list(BINDING).requirements()).hasSize(3); // acme's cached board is still acme's
    }

    @Test
    void deletingIsTheOtherSystemsDecision() {
        World w = jiraWorld(FakeJiraMcp.Mode.JIRA, 3);

        assertThatThrownBy(() -> w.source.delete(BINDING, "EXT-1"))
                .isInstanceOf(MappingException.class)
                .hasMessageContaining("外部需求要在对方系统里删除");
        assertThat(w.fake.calls).doesNotContain("jira_delete_issue");
    }

    // --- fixtures ---

    private World jiraWorld(FakeJiraMcp.Mode mode, int issues) {
        return jiraWorld(mode, issues, null);
    }

    /** {@code hash}: the toolsHash a confirmed mapping carries; null means the fake's own, as it is now. */
    private World jiraWorld(FakeJiraMcp.Mode mode, int issues, String hash) {
        FakeJiraMcp fake = new FakeJiraMcp(mode, issues);
        FakeMcpServer server;
        try {
            server = new FakeMcpServer(fake);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        servers.add(server);
        ConnectorService connectors = mock(ConnectorService.class);
        when(connectors.authMethod(CONNECTOR)).thenReturn(Optional.of(ConnectorAuthMethod.SHARED_AND_PERSONAL));
        when(connectors.connectorName(CONNECTOR)).thenReturn(Optional.of("Jira"));
        when(connectors.specForRead(eq(CONNECTOR), anyString()))
                .thenAnswer(i -> Optional.of(spec(server.url(), "Bearer " + i.getArgument(1))));
        when(connectors.specForWrite(eq(CONNECTOR), anyString()))
                .thenAnswer(i -> Optional.of(spec(server.url(), "Bearer " + i.getArgument(1))));

        MemConfigs configs = new MemConfigs();
        configs.save(new RequirementSourceConfig(RequirementSourceConfig.MCP, CONNECTOR,
                mapping(hash == null ? fake.toolsHash() : hash), RequirementSourceConfig.State.ACTIVE,
                "admin", Instant.now(), Instant.now()));
        List<Object> events = new ArrayList<>();
        McpClient client = new McpClient();
        McpRequirementSource source = new McpRequirementSource(configs, connectors, new MappingRunner(client), client);
        source.setEvents(events::add);
        source.setEgress(new EgressGuard(List.of("127.0.0.1")));
        return new World(server, fake, connectors, configs, source, events);
    }

    private static McpServerSpec spec(String url, String authorization) {
        return new McpServerSpec("jira", ConnectorTransport.HTTP, url, Map.of("Authorization", authorization),
                null, null, null);
    }

    private static int searchCalls(FakeJiraMcp fake) {
        return (int) fake.calls.stream().filter("jira_search"::equals).count();
    }

    /** The board cache is a 30-second map; ageing its snapshot beats sleeping half a minute in a test. */
    @SuppressWarnings("unchecked")
    private static void ageBoardCache(McpRequirementSource source) throws Exception {
        Field field = McpRequirementSource.class.getDeclaredField("boards");
        field.setAccessible(true);
        Map<Object, Object> boards = (Map<Object, Object>) field.get(source);
        for (Map.Entry<Object, Object> e : boards.entrySet()) {
            Object snapshot = e.getValue();
            Class<?> type = snapshot.getClass();
            Field requirements = type.getDeclaredField("requirements");
            requirements.setAccessible(true);
            Field truncated = type.getDeclaredField("truncated");
            truncated.setAccessible(true);
            var constructor = type.getDeclaredConstructor(long.class, List.class, boolean.class, boolean.class,
                    String.class);
            constructor.setAccessible(true);
            e.setValue(constructor.newInstance(System.nanoTime() - Duration.ofMinutes(5).toNanos(),
                    requirements.get(snapshot), truncated.getBoolean(snapshot), false, null));
        }
    }

    private record World(FakeMcpServer server, FakeJiraMcp fake, ConnectorService connectors, MemConfigs configs,
                         McpRequirementSource source, List<Object> events) {

        void authorize(String viewer, String token) {
            when(connectors.specForRead(eq(CONNECTOR), eq(viewer)))
                    .thenReturn(Optional.of(spec(server.url(), "Bearer " + token)));
            when(connectors.specForWrite(eq(CONNECTOR), eq(viewer)))
                    .thenReturn(Optional.of(spec(server.url(), "Bearer " + token)));
        }

        /** Reads as this viewer fall back to the company credential, writes have none of their own. */
        void companyOnly(String viewer) {
            when(connectors.specForRead(eq(CONNECTOR), eq(viewer)))
                    .thenReturn(Optional.of(spec(server.url(), "Bearer company-token")));
            when(connectors.specForWrite(eq(CONNECTOR), eq(viewer))).thenReturn(Optional.empty());
        }

        void pointReadsAt(String url) {
            when(connectors.specForRead(eq(CONNECTOR), anyString()))
                    .thenAnswer(i -> Optional.of(spec(url, "Bearer " + i.getArgument(1))));
        }
    }

    /** One configuration per company, as the real store is scoped by {@code TenantContext}. */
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

    /** The Jira-shaped mapping a confirmed setup would carry. */
    static String mapping(String toolsHash) {
        return """
                {
                  "toolsHash": "%s",
                  "ops": {
                    "list": { "tool": "jira_search",
                              "args": { "jql": "project = {{project}} ORDER BY updated DESC",
                                        "startAt": "{{offset}}", "maxResults": 100 },
                              "items": "$.issues[*]",
                              "fields": { "key": "$.key", "title": "$.fields.summary",
                                          "status": "$.fields.status.name", "priority": "$.fields.priority.name",
                                          "description": "$.fields.description" },
                              "next": { "offset": "$.nextStart", "until": "$.total" } },
                    "get": { "tool": "jira_get", "args": { "key": "{{key}}" },
                             "fields": { "key": "$.key", "title": "$.fields.summary",
                                         "status": "$.fields.status.name", "priority": "$.fields.priority.name",
                                         "description": "$.fields.description" } },
                    "projects": { "tool": "jira_projects", "args": {}, "items": "$.projects[*]",
                                  "fields": { "key": "$.key", "name": "$.name" } },
                    "create": { "tool": "jira_create",
                                "args": { "project": "{{project}}", "summary": "{{title}}",
                                          "description": "{{description}}", "priority": "{{priorityExternal}}" },
                                "returns": { "key": "$.key" } },
                    "update": { "tool": "jira_update",
                                "args": { "key": "{{key}}", "summary": "{{title}}",
                                          "description": "{{description}}", "priority": "{{priorityExternal}}" } },
                    "transition": { "tool": "jira_transition",
                                    "args": { "key": "{{key}}", "status": "{{statusExternal}}" } }
                  },
                  "statusMap": { "To Do": "todo", "In Progress": "doing", "Done": "done", "Blocked": "parked" },
                  "statusBack": { "todo": "To Do", "doing": "In Progress", "done": "Done", "parked": "Blocked" },
                  "priorityMap": { "High": "high", "Medium": "normal", "Low": "low" }
                }
                """.formatted(toolsHash);
    }
}
