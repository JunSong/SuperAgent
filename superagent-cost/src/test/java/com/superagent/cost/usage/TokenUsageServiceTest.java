package com.superagent.cost.usage;

import com.superagent.api.usage.UsageDtos;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.gateway.GatewayReportMode;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecord;
import com.superagent.core.usage.UsageStore;
import com.superagent.core.user.UserStore;
import com.superagent.cost.ModelPriceService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tokens are kept on whoever the run was for, and priced by list price the way the vendor bills them. */
class TokenUsageServiceTest {

    private final List<UsageRecord> rows = new ArrayList<>();
    private final UsageStore store = new UsageStore() {
        @Override public void save(UsageRecord r) { rows.add(r); }
        @Override public UsageRecord latestChatTurn(String sessionId) { return null; }
        @Override public List<UsageRecord> forTask(String taskId) { return rows.stream().filter(r -> taskId.equals(r.taskId())).toList(); }
        @Override public List<UsageRecord> between(String user, Instant from, Instant to) {
            return rows.stream().filter(r -> user == null || user.equals(r.user()))
                    .filter(r -> !r.at().isBefore(from) && r.at().isBefore(to)).toList();
        }
    };
    private final ModelPriceService prices = mock(ModelPriceService.class);
    private final com.superagent.core.task.TaskStore tasks = mock(com.superagent.core.task.TaskStore.class);
    private final TokenUsageService service = new TokenUsageService(store, prices, mock(AgentStore.class), mock(UserStore.class), tasks);

    @Test
    void pricesLikeTheVendorAndAddsUpPerTaskAndPerPerson() {
        when(prices.price("claude-haiku-4-5")).thenReturn(Optional.of(new ModelPriceService.Price(1, 5, null, null, "anthropic")));
        when(prices.price("unknown-model")).thenReturn(Optional.empty());

        // A real Claude Code run: its own cost was 0.0458055; ours, from the list price, comes to the same.
        Double usd = service.record(new UsageContext("ada", UsageContext.SOURCE_TASK, "dev", "t1", null, "claude"),
                "[{\"model\":\"claude-haiku-4-5\",\"input\":908,\"cacheRead\":0,\"cacheWrite\":35266,\"cacheWrite1h\":0,"
                        + "\"output\":163,\"reasoning\":149,\"cliCostUsd\":0.0458055}]");
        assertThat(usd).isCloseTo(0.0458055, within(1e-9));

        service.record(new UsageContext("ada", UsageContext.SOURCE_MODEL_CHOICE, null, "t1", null, "claude"),
                "[{\"model\":\"unknown-model\",\"input\":10,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":5,\"reasoning\":0}]");
        service.record(new UsageContext("bob", UsageContext.SOURCE_CHAT, "dev", null, "s1", "codex"),
                "[{\"model\":\"claude-haiku-4-5\",\"input\":1000000,\"cacheRead\":1000000,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":0,\"reasoning\":0}]");

        // What a runner actually emits is what gets recorded (the serializer, not a hand-written payload).
        List<String> emitted = new ArrayList<>();
        com.superagent.runtime.cli.Tokens.emit(e -> emitted.add(e.payload()), "s", 1, List.of(
                new com.superagent.core.usage.TokenUsage("claude-haiku-4-5", 1, 2, 3, 1, 4, 1, null),
                new com.superagent.core.usage.TokenUsage("claude-haiku-4-5", 0, 0, 0, 0, 0, 0, null))); // nothing used: dropped
        assertThat(service.record(new UsageContext("ada", UsageContext.SOURCE_TASK, null, "t1", null, "claude"),
                emitted.get(0))).isNotNull();
        rows.remove(rows.size() - 1);

        UsageDtos.Task task = service.forTask("t1");
        assertThat(task.rows()).extracting(UsageDtos.Row::source).containsExactly("task", "model_choice");
        assertThat(task.total().total()).isEqualTo(908 + 35266 + 163 + 15);
        assertThat(task.total().costPartial()).isTrue(); // one model has no price
        assertThat(task.byModel()).extracting(UsageDtos.Total::key).containsExactly("claude-haiku-4-5", "unknown-model");

        // Cache reads at a tenth of the input price when the directory lists none.
        UsageDtos.Summary bob = service.summary("bob", Instant.EPOCH, Instant.now(), ZoneOffset.UTC);
        assertThat(bob.total().costUsd()).isCloseTo(1.1, within(1e-9));
        assertThat(service.summary(null, Instant.EPOCH, Instant.now(), ZoneOffset.UTC).byUser())
                .extracting(UsageDtos.Total::key).containsExactlyInAnyOrder("ada", "bob");

        // Two kinds: ada's task (named, with its models), bob's chat under the agent it was with.
        when(tasks.findTask("t1")).thenReturn(Optional.of(new com.superagent.core.task.Task("t1", "写周报", null,
                com.superagent.core.task.TaskSource.WEB_CHAT, null, null, "general", com.superagent.core.task.TaskStatus.DONE, 100,
                java.math.BigDecimal.ZERO, "claude-haiku-4-5", com.superagent.core.chat.AgentType.CLAUDE, null, "ada", null,
                Instant.now(), null, null, Instant.now(), null)));
        UsageDtos.Summary ada = service.summary("ada", Instant.EPOCH, Instant.now(), ZoneOffset.UTC);
        assertThat(ada.tasks()).singleElement().satisfies(t -> {
            assertThat(t.label()).isEqualTo("写周报");
            assertThat(t.models()).containsExactly("claude-haiku-4-5", "unknown-model");
            assertThat(t.runs()).isEqualTo(2);
        });
        assertThat(ada.agents()).isEmpty();
        assertThat(bob.agents()).singleElement().extracting(UsageDtos.Total::key).isEqualTo("dev");
        assertThat(bob.agentTotal().total()).isEqualTo(bob.total().total());
    }

    /**
     * On an employee's computer, on its CLI's own sign-in: the company's spend by default, priced like any other run;
     * a company that says those accounts are the employees' own keeps their tokens and puts no money on them.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aRunOnAComputersOwnSignInIsTheCompanysUnlessItSaysOtherwise() {
        when(prices.price("Qwen4-Max")).thenReturn(Optional.of(new ModelPriceService.Price(1, 5, null, null, "qwen")));
        String used = "[{\"model\":\"Qwen4-Max\",\"input\":1000,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,"
                + "\"output\":200,\"reasoning\":0,\"cliCostUsd\":0.5}]";
        UsageContext onTheirComputer = new UsageContext("cy", UsageContext.SOURCE_TASK, null, "t9", null, "qoder").onLocalAccount();

        Double usd = service.record(onTheirComputer, used);
        assertThat(usd).as("tokens × price, not the CLI's own figure").isCloseTo(0.002, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(service.summary("cy", Instant.EPOCH, Instant.now(), ZoneOffset.UTC).localAccountTotal().total()).isZero();

        org.springframework.beans.factory.ObjectProvider<com.superagent.core.usage.OwnAccountBilling> theirs =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(theirs.getIfAvailable()).thenReturn(() -> false);
        service.setOwnAccountBilling(theirs);
        assertThat(service.record(new UsageContext("cy", UsageContext.SOURCE_TASK, null, "t10", null, "qoder").onLocalAccount(), used)).isNull();
        UsageDtos.Summary cy = service.summary("cy", Instant.EPOCH, Instant.now(), ZoneOffset.UTC);
        assertThat(cy.localAccountTotal().total()).isEqualTo(1200);
        assertThat(cy.localAccountTotal().costUsd()).isNull();
        assertThat(service.forTask("t10").rows()).singleElement().satisfies(r -> {
            assertThat(r.costUsd()).isNull();
            assertThat(r.cliCostUsd()).isNull();
        });
    }

    @Test
    void aComplexTasksCostIncludesItsSubtasks() {
        List<com.superagent.core.task.TaskLink> links = List.of(
                new com.superagent.core.task.TaskLink("sub1", "main", null, Instant.now()),
                new com.superagent.core.task.TaskLink("sub2", "main", null, Instant.now()));
        service.setLinks(new com.superagent.core.task.TaskLinkStore() {
            @Override public void save(com.superagent.core.task.TaskLink link) { }
            @Override public Optional<com.superagent.core.task.TaskLink> find(String id) { return Optional.empty(); }
            @Override public List<com.superagent.core.task.TaskLink> all() { return links; }
        });
        for (String t : List.of("main", "sub1", "sub2")) {
            service.record(new UsageContext("ada", UsageContext.SOURCE_TASK, null, t, null, "codex"),
                    "[{\"model\":\"m\",\"input\":100,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":10,\"reasoning\":0}]");
        }

        UsageDtos.Task main = service.forTask("main");
        assertThat(main.total().total()).isEqualTo(330);
        assertThat(main.byTask()).extracting(UsageDtos.Total::key).containsExactlyInAnyOrder("main", "sub1", "sub2");
        // On the usage page the subtasks show under their complex task, not as tasks of their own.
        assertThat(service.summary("ada", Instant.EPOCH, Instant.now(), ZoneOffset.UTC).tasks())
                .singleElement().satisfies(t -> assertThat(t.key()).isEqualTo("main"));
    }

    @Test
    void shadowGatewayRowsDoNotInflateSummaryOrCsv() {
        Instant at = Instant.parse("2026-11-15T12:00:00Z");
        String runId = "run-shared-1";
        rows.add(new UsageRecord("cli1", at, "ada", UsageContext.SOURCE_CHAT, "dev", null, "chat-session-1",
                "deepseek", "cli-model", 600, 0, 0, 0, 0, 0, 0, null, null, null, null, null, 0, 0, 0, null, runId));
        rows.add(new UsageRecord("g1", at, "ada", UsageContext.SOURCE_GATEWAY, null, null, null, "deepseek",
                "deepseek-chat", 600, 0, 0, 0, 0, 0, 0, null, null, null, null, null, 0, 0, 0, null, runId));
        // Saved GATEWAY_PRIMARY must not change product totals after the ledger split.
        service.setGatewayReportForTest(() -> GatewayReportMode.GATEWAY_PRIMARY);

        UsageDtos.Summary s = service.summary("ada", Instant.EPOCH, Instant.now(), ZoneOffset.UTC);
        assertThat(s.reportMode()).isEqualTo("LEGACY");
        assertThat(s.total().total()).isEqualTo(600);
        assertThat(service.exportCsv("ada", Instant.EPOCH, Instant.now(), ZoneOffset.UTC))
                .contains("cli-model")
                .doesNotContain("gateway");
        // Raw store still holds both sources for reconciliation.
        assertThat(store.between("ada", Instant.EPOCH, Instant.now())).hasSize(2);
    }

    @Test
    void shadowMismatchKeepsCliTotalAndBothRowsInStore() {
        Instant at = Instant.parse("2026-11-15T12:00:00Z");
        String runId = "run-diff";
        rows.add(new UsageRecord("cli1", at, "ada", UsageContext.SOURCE_CHAT, "dev", null, "s",
                "deepseek", "cli-model", 600, 0, 0, 0, 0, 0, 0, null, null, null, null, null, 0, 0, 0, null, runId));
        rows.add(new UsageRecord("g1", at, "ada", UsageContext.SOURCE_GATEWAY, null, null, null, "deepseek",
                "deepseek-chat", 590, 0, 0, 0, 0, 0, 0, null, null, null, null, null, 0, 0, 0, null, runId));

        assertThat(service.summary("ada", Instant.EPOCH, Instant.now(), ZoneOffset.UTC).total().total()).isEqualTo(600);
        long shadow = store.between("ada", Instant.EPOCH, Instant.now()).stream()
                .filter(r -> UsageContext.SOURCE_GATEWAY.equals(r.source())).mapToLong(UsageRecord::total).sum();
        assertThat(shadow).isEqualTo(590);
    }

    @Test
    void historicalCliWithoutRunIdStillCounts() {
        rows.add(new UsageRecord("hist", Instant.parse("2026-11-01T10:00:00Z"), "ada", UsageContext.SOURCE_CHAT,
                "dev", null, "old-session", "deepseek", "deepseek-chat", 10, 0, 0, 0, 0, 0, 0, null, null));
        rows.add(new UsageRecord("g1", Instant.parse("2026-11-15T12:00:00Z"), "ada", UsageContext.SOURCE_GATEWAY,
                null, null, null, "deepseek", "deepseek-chat", 42, 0, 0, 0, 0, 0, 0, null, null, null, null, null,
                0, 0, 0, null, "gw-turn"));

        assertThat(service.summary("ada", Instant.EPOCH, Instant.now(), ZoneOffset.UTC).total().total()).isEqualTo(10);
    }

    @Test
    void legacySummaryIgnoresGatewaySourceRows() {
        rows.add(new UsageRecord("g1", Instant.now(), "ada", UsageContext.SOURCE_GATEWAY, null, null, null, "deepseek",
                "m", 100, 0, 0, 0, 0, 0, 0, null, null, null, null, null, 0, 0, 0, null, "t"));
        service.record(new UsageContext("ada", UsageContext.SOURCE_CHAT, null, null, "s", "deepseek"),
                "[{\"model\":\"cli\",\"input\":7,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":0,\"reasoning\":0}]");
        UsageDtos.Summary s = service.summary("ada", Instant.EPOCH, Instant.now(), ZoneOffset.UTC);
        assertThat(s.reportMode()).isEqualTo("LEGACY");
        assertThat(s.total().total()).isEqualTo(7);
    }

    @Test
    void stampsProjectOnRecordAndGroupsSpendByProject() {
        when(prices.price("m")).thenReturn(Optional.of(new ModelPriceService.Price(1, 1, null, null, "x")));
        com.superagent.core.project.ProjectAccess access = mock(com.superagent.core.project.ProjectAccess.class);
        when(access.projectOfTask("t1")).thenReturn(Optional.of("p1"));
        when(access.projectOfAgent("dev")).thenReturn(Optional.of("p2"));
        when(access.projectsOf("ada")).thenReturn(List.of(
                new com.superagent.core.project.Project("p1", "Alpha", null, "ada",
                        com.superagent.core.project.ProjectStatus.ACTIVE, Instant.now(), Instant.now(), null),
                new com.superagent.core.project.Project("p2", "Beta", null, "ada",
                        com.superagent.core.project.ProjectStatus.ACTIVE, Instant.now(), Instant.now(), null)));
        service.setProjects(access);
        com.superagent.core.project.ProjectStore projectStore = mock(com.superagent.core.project.ProjectStore.class);
        when(projectStore.list()).thenReturn(List.of(
                new com.superagent.core.project.Project("p1", "Alpha", null, "ada",
                        com.superagent.core.project.ProjectStatus.ACTIVE, Instant.now(), Instant.now(), null),
                new com.superagent.core.project.Project("p2", "Beta", null, "ada",
                        com.superagent.core.project.ProjectStatus.ACTIVE, Instant.now(), Instant.now(), null)));
        service.setProjectStore(projectStore);

        service.record(new UsageContext("ada", UsageContext.SOURCE_TASK, "dev", "t1", null, "claude"),
                "[{\"model\":\"m\",\"input\":1000000,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":0,\"reasoning\":0}]");
        service.record(new UsageContext("ada", UsageContext.SOURCE_CHAT, "dev", null, "s1", "claude"),
                "[{\"model\":\"m\",\"input\":2000000,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":0,\"reasoning\":0}]");
        service.record(new UsageContext("ada", UsageContext.SOURCE_FILE_TAGS, null, null, null, "claude"),
                "[{\"model\":\"m\",\"input\":500000,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":0,\"reasoning\":0}]");

        assertThat(rows).extracting(UsageRecord::projectId).containsExactly("p1", "p2", null);
        UsageDtos.Summary summary = service.summary("ada", Instant.EPOCH, Instant.now(), ZoneOffset.UTC);
        assertThat(summary.byProject()).extracting(UsageDtos.Total::key).containsExactly("p2", "p1", "");
        assertThat(summary.byProject()).extracting(UsageDtos.Total::label).containsExactly("Beta", "Alpha", "");
    }

    @Test
    void projectLookupFailureStillRecordsUsageWithoutProject() {
        when(prices.price("m")).thenReturn(Optional.of(new ModelPriceService.Price(1, 1, null, null, "x")));
        com.superagent.core.project.ProjectAccess access = mock(com.superagent.core.project.ProjectAccess.class);
        when(access.projectOfTask("t1")).thenThrow(new RuntimeException("mysql down"));
        service.setProjects(access);

        Double usd = service.record(new UsageContext("ada", UsageContext.SOURCE_TASK, "dev", "t1", null, "claude"),
                "[{\"model\":\"m\",\"input\":1000000,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":0,\"reasoning\":0}]");

        assertThat(usd).isNotNull();
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.projectId()).isNull();
            assertThat(r.taskId()).isEqualTo("t1");
            assertThat(r.total()).isEqualTo(1_000_000);
        });
    }

    @Test
    void missingTenantOnProjectLookupIsNotSwallowed() {
        com.superagent.core.project.ProjectAccess access = mock(com.superagent.core.project.ProjectAccess.class);
        when(access.projectOfTask("t1")).thenThrow(new IllegalStateException(
                "No company context: this work must run inside TenantContext.run(companyId, …)"));
        service.setProjects(access);

        assertThatThrownBy(() -> service.record(
                new UsageContext("ada", UsageContext.SOURCE_TASK, "dev", "t1", null, "claude"),
                "[{\"model\":\"m\",\"input\":1,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":0,\"reasoning\":0}]"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No company context");
        assertThat(rows).isEmpty();
    }

    @Test
    void personalUsageHidesNamesForProjectsViewerLeft() {
        when(prices.price("m")).thenReturn(Optional.of(new ModelPriceService.Price(1, 1, null, null, "x")));
        Instant now = Instant.now();
        rows.add(new UsageRecord("r1", now, "ada", "task", null, "t1", null, "claude", "m",
                100, 0, 0, 0, 0, 0, 0, 0.1, null, null, "p-left", null, 0, 0, 0, null));
        rows.add(new UsageRecord("r2", now, "ada", "chat", "dev", null, null, "claude", "m",
                200, 0, 0, 0, 0, 0, 0, 0.2, null, null, "p-still", null, 0, 0, 0, null));

        com.superagent.core.project.ProjectAccess access = mock(com.superagent.core.project.ProjectAccess.class);
        when(access.projectsOf("ada")).thenReturn(List.of(
                new com.superagent.core.project.Project("p-still", "Still here", null, "ada",
                        com.superagent.core.project.ProjectStatus.ACTIVE, now, now, null)));
        service.setProjects(access);
        com.superagent.core.project.ProjectStore projectStore = mock(com.superagent.core.project.ProjectStore.class);
        when(projectStore.list()).thenReturn(List.of(
                new com.superagent.core.project.Project("p-left", "Secret rename", null, "bob",
                        com.superagent.core.project.ProjectStatus.ACTIVE, now, now, null),
                new com.superagent.core.project.Project("p-still", "Still here", null, "ada",
                        com.superagent.core.project.ProjectStatus.ACTIVE, now, now, null)));
        service.setProjectStore(projectStore);

        UsageDtos.Summary mine = service.summary("ada", Instant.EPOCH, Instant.now().plusSeconds(1), ZoneOffset.UTC);
        assertThat(mine.byProject()).filteredOn(t -> "p-left".equals(t.key())).singleElement()
                .extracting(UsageDtos.Total::label).isEqualTo("");
        assertThat(mine.byProject()).filteredOn(t -> "p-still".equals(t.key())).singleElement()
                .extracting(UsageDtos.Total::label).isEqualTo("Still here");

        UsageDtos.Summary company = service.summary(null, Instant.EPOCH, Instant.now().plusSeconds(1), ZoneOffset.UTC);
        assertThat(company.byProject()).filteredOn(t -> "p-left".equals(t.key())).singleElement()
                .extracting(UsageDtos.Total::label).isEqualTo("Secret rename");
    }

    @Test
    void personalUsageDoesNotFallBackToCompanyProjectStoreWithoutAccess() {
        Instant now = Instant.now();
        rows.add(new UsageRecord("r1", now, "ada", "task", null, "t1", null, "claude", "m",
                100, 0, 0, 0, 0, 0, 0, 0.1, null, null, "p1", null, 0, 0, 0, null));
        // No ProjectAccess: personal view must not read ProjectStore.list() for live names.
        com.superagent.core.project.ProjectStore projectStore = mock(com.superagent.core.project.ProjectStore.class);
        when(projectStore.list()).thenReturn(List.of(
                new com.superagent.core.project.Project("p1", "Should not leak", null, "bob",
                        com.superagent.core.project.ProjectStatus.ACTIVE, now, now, null)));
        service.setProjectStore(projectStore);

        UsageDtos.Summary mine = service.summary("ada", Instant.EPOCH, Instant.now().plusSeconds(1), ZoneOffset.UTC);
        assertThat(mine.byProject()).filteredOn(t -> "p1".equals(t.key())).singleElement()
                .extracting(UsageDtos.Total::label).isEqualTo("");
        org.mockito.Mockito.verify(projectStore, org.mockito.Mockito.never()).list();
    }

    @Test
    void showsAmountsInTheCompanysCurrencyAndFallsBackToUsdWhenItCannotBeRead() {
        when(prices.price("m")).thenReturn(Optional.of(new ModelPriceService.Price(1, 1, null, null, "x")));
        service.record(new UsageContext("ada", UsageContext.SOURCE_TASK, "dev", "t1", null, "claude"),
                "[{\"model\":\"m\",\"input\":1000000,\"cacheRead\":0,\"cacheWrite\":0,\"cacheWrite1h\":0,\"output\":0,\"reasoning\":0}]");
        assertThat(service.forTask("t1").total().displayAmount()).isCloseTo(1.0, within(1e-9)); // no settings: USD

        com.superagent.platform.settings.SettingsService settings = mock(com.superagent.platform.settings.SettingsService.class);
        when(settings.displayCurrency()).thenReturn("CNY");
        when(settings.cnyExchangeRate()).thenReturn(new java.math.BigDecimal("7.2"));
        service.setSettings(settings);
        UsageDtos.Task task = service.forTask("t1");
        assertThat(task.displayCurrency()).isEqualTo("CNY");
        assertThat(task.total().costUsd()).isCloseTo(1.0, within(1e-9)); // kept in USD
        assertThat(task.total().displayAmount()).isCloseTo(7.2, within(1e-9));
        assertThat(task.byModel().get(0).displayAmount()).isCloseTo(7.2, within(1e-9));

        when(settings.displayCurrency()).thenThrow(new IllegalStateException("no company"));
        assertThat(service.forTask("t1")).satisfies(t -> {
            assertThat(t.displayCurrency()).isEqualTo("USD");
            assertThat(t.total().displayAmount()).isCloseTo(1.0, within(1e-9));
        });
    }
}
