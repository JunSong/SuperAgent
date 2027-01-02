package com.superagent.assets;

import com.superagent.agent.AgentPermissions;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.asset.AssetItem;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetQuery;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.asset.AssetStore;
import com.superagent.core.asset.AssetSyncState;
import com.superagent.core.asset.AssetSyncStore;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.file.FileFolderStore;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileKind;
import com.superagent.core.glossary.GlossaryTerm;
import com.superagent.core.memory.MemoryFact;
import com.superagent.core.memory.MemoryScope;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectStatus;
import com.superagent.core.skill.Skill;
import com.superagent.core.task.TaskAgentStore;
import com.superagent.core.task.TaskStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserSource;
import com.superagent.files.FileService;
import com.superagent.files.FileStorageService;
import com.superagent.glossary.GlossaryService;
import com.superagent.knowledge.KnowledgeBasePermissions;
import com.superagent.platform.memory.CompanyMemoryService;
import com.superagent.skills.SkillPermissions;
import com.superagent.storage.jdbc.InCompany;
import com.superagent.storage.jdbc.PgAgentMemberStore;
import com.superagent.storage.jdbc.PgAgentStore;
import com.superagent.storage.jdbc.PgAssetReconcileTx;
import com.superagent.storage.jdbc.PgAssetStore;
import com.superagent.storage.jdbc.PgAssetSyncStore;
import com.superagent.storage.jdbc.PgFileFolderStore;
import com.superagent.storage.jdbc.PgGlossaryStore;
import com.superagent.storage.jdbc.PgKnowledgeBaseStore;
import com.superagent.storage.jdbc.PgMemoryFactStore;
import com.superagent.storage.jdbc.PgMemorySummaryStore;
import com.superagent.storage.jdbc.PgProjectFolderStore;
import com.superagent.storage.jdbc.PgProjectItemStore;
import com.superagent.storage.jdbc.PgProjectStore;
import com.superagent.storage.jdbc.PgSkillStore;
import com.superagent.storage.jdbc.PgTestDb;
import com.superagent.storage.jdbc.PgUserStore;
import com.superagent.storage.jdbc.PgWorkFileStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(InCompany.class)
class AssetLedgerReviewTest {

    @TempDir
    Path tmp;

    private PgWorkFileStore files;
    private PgAgentStore agents;
    private PgSkillStore skills;
    private PgProjectStore projects;
    private PgGlossaryStore glossary;
    private PgMemoryFactStore facts;
    private PgAssetStore assets;
    private PgAssetSyncStore syncStore;
    private PgUserStore users;
    private JdbcTemplate jdbc;
    private AssetSources sources;

    @BeforeEach
    void setUp() {
        jdbc = PgTestDb.fresh("assets-review");
        files = new PgWorkFileStore(jdbc);
        agents = new PgAgentStore(jdbc);
        skills = new PgSkillStore(jdbc);
        projects = new PgProjectStore(jdbc);
        glossary = new PgGlossaryStore(jdbc);
        facts = new PgMemoryFactStore(jdbc);
        assets = new PgAssetStore(jdbc);
        syncStore = new PgAssetSyncStore(jdbc);
        users = new PgUserStore(jdbc);
        Instant t = Instant.parse("2027-01-01T00:00:00Z");
        users.save(user("ada", Set.of("ADMIN", "USER"), t));
        users.save(user("bob", Set.of("USER"), t));
        users.save(user("carl", Set.of("USER"), t));
        sources = new AssetSources(files, agents, new PgAgentMemberStore(jdbc), skills, projects,
                new PgProjectItemStore(jdbc), new PgProjectFolderStore(jdbc), glossary,
                new PgKnowledgeBaseStore(jdbc), facts, new PgMemorySummaryStore(jdbc));
    }

    @Test
    void departmentViewerSeesTheProjectButNotItsMemoryOrGlossary() {
        Instant t = Instant.parse("2027-01-01T06:00:00Z");
        projects.save(project("p1", "交付", "bob", t));
        facts.save(fact("mf2", MemoryScope.PROJECT, "p1", t));
        glossary.save(new GlossaryTerm("g2", "p1", "交付", List.of(), null, GlossaryTerm.MANUAL, null, "bob", t, t));
        AssetCatalogService catalog = catalog(access(true, false));
        sync().reconcile();

        assertThat(catalog.list("carl", "PROJECT", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).contains("p1");
        assertThat(catalog.list("carl", "MEMORY", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).doesNotContain("PROJECT:p1");
        assertThat(catalog.list("carl", "GLOSSARY", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).doesNotContain("project:p1");
        String memoryId = assets.findBySource(AssetKind.MEMORY, "PROJECT:p1").orElseThrow().id();
        String glossaryId = assets.findBySource(AssetKind.GLOSSARY, "project:p1").orElseThrow().id();
        assertThatThrownBy(() -> catalog.get("carl", memoryId)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> catalog.get("carl", glossaryId)).isInstanceOf(NotFoundException.class);

        var adminMemory = catalog.get("ada", memoryId);
        assertThat(adminMemory.contentAllowed()).isFalse();
    }

    @Test
    void aMemberWithoutViewDoesNotSeeTheProjectRow() {
        Instant t = Instant.parse("2027-01-01T06:10:00Z");
        projects.save(project("p1", "交付", "bob", t));
        AssetCatalogService catalog = catalog(access(false, true));
        sync().reconcile();

        assertThat(catalog.list("bob", "PROJECT", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).doesNotContain("p1");
    }

    @Test
    void emptyCompanyGlossaryStaysAndSuspendedAgentIsMarked() {
        Instant t = Instant.parse("2027-01-01T06:20:00Z");
        agents.create(new Agent("ag1", "写作", null, null, null, null, AgentStatus.SUSPENDED, "bob",
                AgentKind.STANDARD, t, t));
        AssetSyncService sync = sync();
        sync.reconcile();
        var company = assets.findBySource(AssetKind.GLOSSARY, "company").orElseThrow();
        assertThat(company.extraJson()).contains("\"terms\":0");
        String id = company.id();

        glossary.save(new GlossaryTerm("g1", null, "台账", List.of(), null, GlossaryTerm.MANUAL, null, "ada", t, t));
        sync.reconcile();
        assertThat(assets.findBySource(AssetKind.GLOSSARY, "company")).get().extracting(AssetItem::id).isEqualTo(id);
        glossary.delete("g1");
        sync.reconcile();
        assertThat(assets.findBySource(AssetKind.GLOSSARY, "company")).get()
                .extracting(AssetItem::id, AssetItem::status)
                .containsExactly(id, AssetStatus.ACTIVE);

        AssetCatalogService catalog = catalog(access(true, true));
        var agent = catalog.get("bob", assets.findBySource(AssetKind.AGENT, "ag1").orElseThrow().id());
        assertThat(agent.extra().get("suspended")).isEqualTo(true);

        agents.update(new Agent("ag1", "写作", null, null, null, null, AgentStatus.ACTIVE, "bob",
                AgentKind.STANDARD, t, t.plusSeconds(3)));
        sync.reconcile();
        assertThat(catalog.get("bob", agent.id()).extra().get("suspended")).isEqualTo(false);
    }

    @Test
    void failedSecondBatchRollsBackAndKeepsTheLastSuccessTime() {
        Instant t = Instant.parse("2027-01-01T06:30:00Z");
        files.save(file("keep", "留下", "bob", t));
        AssetSyncService first = sync();
        first.reconcile();
        AssetSyncState before = syncStore.get().orElseThrow();
        Instant successAt = before.lastReconcileAt();
        for (int i = 0; i < 201; i++) {
            files.save(file("n" + i, "新" + i, "bob", t.plusSeconds(i + 1)));
        }

        AssetStore failing = new FailingSaveAll(assets, 200);
        AssetSyncService broken = new AssetSyncService(failing, syncStore, sources, users, new PgAssetReconcileTx(jdbc));
        assertThatThrownBy(broken::reconcile).isInstanceOf(RuntimeException.class)
                .hasMessage("RECONCILE_FAILED");
        assertThat(assets.findBySource(AssetKind.FILE, "n0")).isEmpty();
        assertThat(assets.findBySource(AssetKind.FILE, "keep")).isPresent();
        AssetSyncState after = syncStore.get().orElseThrow();
        assertThat(after.lastReconcileAt()).isEqualTo(successAt);
        assertThat(after.lastFullAt()).isEqualTo(before.lastFullAt());
        assertThat(after.lastError()).startsWith("RECONCILE_FAILED:");
        assertThat(after.lastError()).doesNotContain("batch");

        AssetCatalogService page = catalog(broken, access(true, true));
        syncStore.save(new AssetSyncState(before.lastFullAt(), Instant.now(), after.lastError()));
        assertThat(page.list("bob", "FILE", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).contains("keep").doesNotContain("n0");
        assertThatThrownBy(() -> page.reconcile("ada")).hasMessage("RECONCILE_FAILED");
    }

    @Test
    void failedSuccessStateSaveRollsBackLedgerWrites() {
        Instant t = Instant.parse("2027-01-01T06:35:00Z");
        files.save(file("keep", "留下", "bob", t));
        sync().reconcile();
        AssetSyncState before = syncStore.get().orElseThrow();
        files.save(file("later", "后来", "bob", t.plusSeconds(3)));
        AssetSyncStore failing = new AssetSyncStore() {
            @Override
            public java.util.Optional<AssetSyncState> get() {
                return syncStore.get();
            }

            @Override
            public void save(AssetSyncState state) {
                if (state.lastError() == null) {
                    throw new IllegalStateException("sync save secret=carl-file");
                }
                syncStore.save(state);
            }
        };
        AssetSyncService broken = new AssetSyncService(assets, failing, sources, users, new PgAssetReconcileTx(jdbc));
        assertThatThrownBy(broken::reconcile).hasMessage("RECONCILE_FAILED");
        assertThat(assets.findBySource(AssetKind.FILE, "later")).isEmpty();
        assertThat(syncStore.get()).get().extracting(AssetSyncState::lastReconcileAt).isEqualTo(before.lastReconcileAt());
        assertThat(syncStore.get().orElseThrow().lastError()).startsWith("RECONCILE_FAILED:");
        assertThat(syncStore.get().orElseThrow().lastError()).doesNotContain("secret");
    }

    @Test
    void twentyStaleReadsReconcileOnce() throws Exception {
        Instant t = Instant.parse("2027-01-01T06:40:00Z");
        files.save(file("f1", "方案", "bob", t));
        AtomicInteger writes = new AtomicInteger();
        AssetStore counting = new CountingStore(assets, writes);
        AssetSyncService sync = new AssetSyncService(counting, syncStore, sources, users, new PgAssetReconcileTx(jdbc));
        sync.reconcile();
        writes.set(0);
        syncStore.save(new AssetSyncState(t, t.minusSeconds(120), null));

        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(20);
        for (int i = 0; i < 20; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    TenantContext.call(InCompany.ID, () -> {
                        sync.ensureFresh();
                        return null;
                    });
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();
        assertThat(writes.get()).isEqualTo(1);
        assertThat(syncStore.get()).get().extracting(AssetSyncState::lastError).isNull();
    }

    @Test
    void mixedVisibilityPagesDoNotSkipOrRepeat() {
        Instant t = Instant.parse("2027-01-01T06:50:00Z");
        for (int i = 0; i < 6; i++) {
            files.save(file("b" + i, "鲍勃" + i, "bob", t.plusSeconds(i)));
            files.save(file("c" + i, "卡尔" + i, "carl", t.plusSeconds(i)));
        }
        AssetCatalogService catalog = catalog(access(true, true));
        sync().reconcile();
        List<String> seen = new ArrayList<>();
        for (int page = 1; page <= 3; page++) {
            catalog.list("bob", "FILE", null, null, null, null, null, page, 2).items()
                    .forEach(item -> seen.add(item.sourceId()));
        }
        assertThat(seen).hasSize(6).doesNotHaveDuplicates().allMatch(id -> id.startsWith("b"));
        assertThat(catalog.list("bob", "FILE", null, null, null, null, null, 1, 2).total()).isEqualTo(6);
        assertThat(assets.list(AssetQuery.of(AssetKind.FILE, null, null, "bob", null, "鲍勃", true))).hasSize(6);
    }

    private AssetSyncService sync() {
        return new AssetSyncService(assets, syncStore, sources, users, new PgAssetReconcileTx(jdbc));
    }

    private ProjectAccess access(boolean visible, boolean member) {
        ProjectAccess projectAccess = mock(ProjectAccess.class);
        when(projectAccess.projectsOf(anyString())).thenReturn(List.of());
        when(projectAccess.visible(anyString(), anyString())).thenReturn(visible);
        when(projectAccess.member(anyString(), anyString())).thenReturn(member);
        when(projectAccess.canReadMemories(anyString(), anyString())).thenReturn(member);
        when(projectAccess.canUse(anyString(), anyString())).thenReturn(member);
        return projectAccess;
    }

    private AssetCatalogService catalog(ProjectAccess projectAccess) {
        return catalog(sync(), projectAccess);
    }

    private AssetCatalogService catalog(AssetSyncService syncService, ProjectAccess projectAccess) {
        FileFolderStore fileFolders = new PgFileFolderStore(jdbc);
        FileService fileAccess = new FileService(files, agents, new PgAgentMemberStore(jdbc), mock(TaskStore.class),
                mock(TaskAgentStore.class), users, mock(FileStorageService.class), fileFolders,
                tmp.resolve("files").toString(), 1);
        AgentPermissions agentAccess = mock(AgentPermissions.class);
        when(agentAccess.permits(anyString(), any(Agent.class), anyString())).thenAnswer(inv -> {
            Agent a = inv.getArgument(1);
            String user = inv.getArgument(0);
            return a != null && user.equals(a.owner());
        });
        SkillPermissions skillAccess = mock(SkillPermissions.class);
        when(skillAccess.permits(anyString(), any(Skill.class), anyString())).thenReturn(true);
        KnowledgeBasePermissions knowledgeAccess = mock(KnowledgeBasePermissions.class);
        when(knowledgeAccess.permits(anyString(), anyString(), anyString())).thenReturn(true);
        CompanyMemoryService companyMemory = mock(CompanyMemoryService.class);
        when(companyMemory.canRead(anyString())).thenReturn(true);
        GlossaryService glossaryAccess = mock(GlossaryService.class);
        when(glossaryAccess.canRead(org.mockito.ArgumentMatchers.nullable(String.class), anyString()))
                .thenAnswer(inv -> inv.getArgument(0) == null
                        || projectAccess.member(inv.getArgument(0), inv.getArgument(1)));
        AssetAccess access = new AssetAccess(users, fileAccess, files, agents, agentAccess, skills, skillAccess,
                new PgKnowledgeBaseStore(jdbc), knowledgeAccess, companyMemory, projectAccess, glossaryAccess);
        return new AssetCatalogService(assets, syncService, access, projects);
    }

    private static User user(String id, Set<String> roles, Instant t) {
        return new User(id, id, id, roles, true, "x", null, null, UserSource.LOCAL, t, t);
    }

    private static WorkFile file(String id, String name, String owner, Instant t) {
        return new WorkFile(id, name, WorkFileKind.DOCUMENT, "text/markdown", 3, WorkFile.INTERNAL, id,
                owner, null, null, WorkFile.ORIGIN_UPLOAD, false, t, t, List.of(), WorkFile.TAGS_PENDING);
    }

    private static Project project(String id, String name, String owner, Instant t) {
        return new Project(id, name, "", owner, ProjectStatus.ACTIVE, t, t, null);
    }

    private static MemoryFact fact(String id, MemoryScope scope, String scopeId, Instant t) {
        return new MemoryFact(id, scope, scopeId, "note", "记住", MemoryFact.Status.ACTIVE, "chat:s1", 1.0, false,
                "bob", null, t, t, null, 0);
    }

    private static final class FailingSaveAll implements AssetStore {
        private final AssetStore delegate;
        private final int failAfter;

        private FailingSaveAll(AssetStore delegate, int failAfter) {
            this.delegate = delegate;
            this.failAfter = failAfter;
        }

        @Override
        public void save(AssetItem item) {
            delegate.save(item);
        }

        @Override
        public void saveAll(List<AssetItem> items) {
            int n = 0;
            for (AssetItem item : items) {
                delegate.save(item);
                if (++n == failAfter) {
                    throw new IllegalStateException("batch 2 secret=carl-file");
                }
            }
        }

        @Override
        public Optional<AssetItem> find(String id) {
            return delegate.find(id);
        }

        @Override
        public Optional<AssetItem> findBySource(AssetKind kind, String sourceId) {
            return delegate.findBySource(kind, sourceId);
        }

        @Override
        public List<AssetItem> list() {
            return delegate.list();
        }

        @Override
        public List<AssetItem> list(AssetKind kind) {
            return delegate.list(kind);
        }
    }

    private static final class CountingStore implements AssetStore {
        private final AssetStore delegate;
        private final AtomicInteger writes;

        private CountingStore(AssetStore delegate, AtomicInteger writes) {
            this.delegate = delegate;
            this.writes = writes;
        }

        @Override
        public void save(AssetItem item) {
            delegate.save(item);
        }

        @Override
        public void saveAll(List<AssetItem> items) {
            writes.incrementAndGet();
            delegate.saveAll(items);
        }

        @Override
        public Optional<AssetItem> find(String id) {
            return delegate.find(id);
        }

        @Override
        public Optional<AssetItem> findBySource(AssetKind kind, String sourceId) {
            return delegate.findBySource(kind, sourceId);
        }

        @Override
        public List<AssetItem> list() {
            return delegate.list();
        }

        @Override
        public List<AssetItem> list(AssetKind kind) {
            return delegate.list(kind);
        }
    }
}
