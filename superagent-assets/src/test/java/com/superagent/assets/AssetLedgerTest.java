package com.superagent.assets;

import com.superagent.agent.AgentPermissions;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentMember;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.asset.AssetSyncState;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.file.FileFolderStore;
import com.superagent.core.file.ProjectFolder;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileKind;
import com.superagent.core.glossary.GlossaryTerm;
import com.superagent.core.knowledge.KnowledgeAuthMode;
import com.superagent.core.knowledge.KnowledgeBase;
import com.superagent.core.knowledge.KnowledgeBaseKind;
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
import com.superagent.core.user.UserStore;
import com.superagent.files.FileService;
import com.superagent.files.FileStorageService;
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
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(InCompany.class)
class AssetLedgerTest {

    @TempDir
    Path tmp;

    private PgWorkFileStore files;
    private PgAgentStore agents;
    private PgAgentMemberStore members;
    private PgSkillStore skills;
    private PgProjectStore projects;
    private PgProjectFolderStore folders;
    private PgGlossaryStore glossary;
    private PgKnowledgeBaseStore knowledge;
    private PgMemoryFactStore facts;
    private PgMemorySummaryStore summaries;
    private PgProjectItemStore projectItems;
    private PgAssetStore assets;
    private PgAssetSyncStore syncStore;
    private PgUserStore users;
    private JdbcTemplate jdbc;
    private AssetSyncService sync;
    private AssetCatalogService catalog;
    private AssetSources sources;

    @BeforeEach
    void setUp() {
        jdbc = PgTestDb.fresh("assets");
        files = new PgWorkFileStore(jdbc);
        agents = new PgAgentStore(jdbc);
        members = new PgAgentMemberStore(jdbc);
        skills = new PgSkillStore(jdbc);
        projects = new PgProjectStore(jdbc);
        folders = new PgProjectFolderStore(jdbc);
        glossary = new PgGlossaryStore(jdbc);
        knowledge = new PgKnowledgeBaseStore(jdbc);
        facts = new PgMemoryFactStore(jdbc);
        summaries = new PgMemorySummaryStore(jdbc);
        projectItems = new PgProjectItemStore(jdbc);
        assets = new PgAssetStore(jdbc);
        syncStore = new PgAssetSyncStore(jdbc);
        users = new PgUserStore(jdbc);
        Instant t = Instant.parse("2027-01-01T00:00:00Z");
        users.save(user("ada", Set.of("ADMIN", "USER"), t));
        users.save(user("bob", Set.of("USER"), t));
        users.save(user("carl", Set.of("USER"), t));

        sources = sources();
        sync = new AssetSyncService(assets, syncStore, sources, users, new PgAssetReconcileTx(jdbc));
        catalog = catalog(sync, users, fileAccess());
    }

    @Test
    void reconcileIsIdempotentAndFollowsRenameTrashAndPurge() {
        Instant t = Instant.parse("2027-01-01T01:00:00Z");
        files.save(file("f1", "方案", "bob", null, t));
        agents.create(agent("ag1", "写作", "bob", AgentKind.STANDARD, t));
        skills.save(skill("sk1", "文风", "personal:bob", "规范", "普通技能", t));
        skills.save(skill("wt1", "写方案", "company", "规范", workTypeText(), t));
        projects.save(project("p1", "交付", "bob", t));

        sync.reconcile();
        long first = assets.list().stream().filter(i -> i.status() != AssetStatus.RETIRED).count();
        sync.reconcile();
        assertThat(assets.list().stream().filter(i -> i.status() != AssetStatus.RETIRED).count()).isEqualTo(first);
        assertThat(assets.findBySource(AssetKind.FILE, "f1")).isPresent();
        assertThat(assets.findBySource(AssetKind.AGENT, "ag1")).isPresent();
        assertThat(assets.findBySource(AssetKind.SKILL, "sk1")).isPresent();
        assertThat(assets.findBySource(AssetKind.WORK_TYPE, "wt1")).isPresent();
        assertThat(assets.findBySource(AssetKind.PROJECT, "p1")).isPresent();

        files.save(file("f1", "方案修订", "bob", null, t.plusSeconds(5)));
        sync.reconcile();
        assertThat(assets.findBySource(AssetKind.FILE, "f1")).get().extracting(i -> i.title()).isEqualTo("方案修订");

        files.save(file("f1", "方案修订", "bob", null, t).markDeleted(t.plusSeconds(9)));
        sync.reconcile();
        assertThat(assets.findBySource(AssetKind.FILE, "f1")).get().extracting(i -> i.status()).isEqualTo(AssetStatus.DELETED);
        assertThat(catalog.list("bob", "FILE", null, null, null, "DELETED", null, 1, 50).items())
                .extracting(i -> i.sourceId()).contains("f1");

        files.remove("f1");
        sync.reconcile();
        assertThat(assets.findBySource(AssetKind.FILE, "f1")).get().extracting(i -> i.status()).isEqualTo(AssetStatus.RETIRED);
        assertThat(catalog.list("bob", "FILE", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).doesNotContain("f1");
    }

    @Test
    void employeesSeeTheirOwnRowsAndCompanySkillsWhileAdminsSeeMetadata() {
        Instant t = Instant.parse("2027-01-01T02:00:00Z");
        files.save(file("fb", "鲍勃的稿", "bob", null, t));
        files.save(file("fc", "卡尔的稿", "carl", null, t));
        skills.save(skill("skc", "公司文风", "company", "规范", "公司技能", t));
        skills.save(skill("skb", "鲍勃技能", "personal:bob", "规范", "个人技能", t));
        sync.reconcile();

        assertThat(catalog.list("carl", null, null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId())
                .contains("fc", "skc")
                .doesNotContain("fb", "skb");
        assertThat(catalog.list("bob", null, null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId())
                .contains("fb", "skb", "skc");

        var admin = catalog.list("ada", "FILE", null, null, null, null, null, 1, 50);
        assertThat(admin.items()).extracting(i -> i.sourceId()).contains("fb", "fc");
        var bobFile = admin.items().stream().filter(i -> "fb".equals(i.sourceId())).findFirst().orElseThrow();
        assertThat(bobFile.contentAllowed()).isFalse();
        assertThat(catalog.summary("ada").total()).isGreaterThanOrEqualTo(catalog.summary("carl").total());
        assertThatThrownBy(() -> catalog.get("carl", bobFile.id())).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> catalog.reconcile("bob")).isInstanceOf(ForbiddenException.class);

        TenantContext.run(InCompany.OTHER, () -> assertThat(assets.list()).isEmpty());
    }

    @Test
    void sharedAgentMembersSeeReadableFilesAndTrashFollowsRelation() {
        Instant t = Instant.parse("2027-01-01T03:00:00Z");
        agents.create(agent("agb", "鲍勃写作", "bob", AgentKind.STANDARD, t));
        members.save(new AgentMember("agb", "carl", "bob", true, t, t));
        files.save(file("shared", "共享稿", "bob", "agb", t));
        files.save(file("trash", "回收", "bob", null, t).markDeleted(t.plusSeconds(3)));
        sync.reconcile();

        assertThat(catalog.list("carl", "FILE", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).contains("shared").doesNotContain("trash");
        var trash = catalog.list("bob", "FILE", null, null, null, "DELETED", null, 1, 50).items().stream()
                .filter(i -> "trash".equals(i.sourceId())).findFirst().orElseThrow();
        assertThat(trash.contentAllowed()).isFalse();
        assertThat(trash.extra().get("restoreAllowed")).isEqualTo(true);
        assertThat(catalog.list("carl", "FILE", null, null, null, "DELETED", null, 1, 50).items())
                .extracting(i -> i.sourceId()).doesNotContain("trash");
    }

    @Test
    void memoryGlossaryKnowledgeAndMountedFilesAreBooked() {
        Instant t = Instant.parse("2027-01-01T04:00:00Z");
        agents.create(agent("agb", "鲍勃写作", "bob", AgentKind.STANDARD, t));
        agents.create(agent("super-bob", "Super", "bob", AgentKind.SUPER, t));
        projects.save(project("p1", "交付", "bob", t));
        files.save(file("mounted", "项目夹里的稿", "bob", null, t));
        folders.save(new ProjectFolder("fd1", "p1", "资料", null, false, t, t));
        folders.place("p1", "mounted", "fd1", "user");
        facts.save(fact("mf1", MemoryScope.AGENT, "agb", t));
        facts.save(fact("mf2", MemoryScope.PROJECT, "p1", t));
        facts.save(fact("mf3", MemoryScope.COMPANY, InCompany.ID, t));
        facts.save(fact("mf4", MemoryScope.AGENT, "super-bob", t));
        glossary.save(new GlossaryTerm("g1", null, "台账", List.of(), null, GlossaryTerm.MANUAL, null, "ada", t, t));
        glossary.save(new GlossaryTerm("g2", "p1", "交付", List.of(), null, GlossaryTerm.MANUAL, null, "bob", t, t));
        knowledge.save(new KnowledgeBase(KnowledgeBase.BUILTIN_ID, "内置", KnowledgeBaseKind.BUILTIN, null, null, true,
                KnowledgeAuthMode.NONE, "ok", null, t, t, t));
        knowledge.save(new KnowledgeBase("kb-ext", "外部库", KnowledgeBaseKind.MCP, "https://example.test/mcp", null,
                true, KnowledgeAuthMode.NONE, "ok", null, t, t, t));
        knowledge.save(new KnowledgeBase("kb-off", "停用库", KnowledgeBaseKind.MCP, "https://example.test/off", null,
                false, KnowledgeAuthMode.NONE, "ok", null, t, t, t));
        sync.reconcile();

        assertThat(assets.findBySource(AssetKind.FILE, "mounted")).get()
                .extracting(i -> i.layer().name(), i -> i.projectId())
                .containsExactly("PROJECT", "p1");
        assertThat(assets.findBySource(AssetKind.MEMORY, "AGENT:agb")).isPresent();
        assertThat(assets.findBySource(AssetKind.MEMORY, "PROJECT:p1")).isPresent();
        assertThat(assets.findBySource(AssetKind.MEMORY, "COMPANY:" + InCompany.ID)).isPresent();
        assertThat(assets.findBySource(AssetKind.GLOSSARY, "company")).isPresent();
        assertThat(assets.findBySource(AssetKind.GLOSSARY, "project:p1")).isPresent();
        assertThat(assets.findBySource(AssetKind.KNOWLEDGE_BASE, "kb-ext")).isPresent();
        assertThat(assets.findBySource(AssetKind.KNOWLEDGE_BASE, KnowledgeBase.BUILTIN_ID)).isEmpty();
        assertThat(assets.findBySource(AssetKind.KNOWLEDGE_BASE, "kb-off")).isEmpty();

        var superMemory = catalog.get("bob", assets.findBySource(AssetKind.MEMORY, "AGENT:super-bob").orElseThrow().id());
        assertThat(superMemory.contentAllowed()).isTrue();
        assertThat(catalog.list("bob", "MEMORY", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).doesNotContain("AGENT:super-bob");
    }

    @Test
    void deletedOrphanKeepsTrashStatusAndFailedReconcileLeavesThePageReadable() {
        Instant t = Instant.parse("2027-01-01T05:00:00Z");
        files.save(file("fc", "卡尔的稿", "carl", null, t).markDeleted(t.plusSeconds(2)));
        sync.reconcile();
        users.save(users.findById("carl").orElseThrow().withEnabled(false));
        sync.reconcile();

        var row = assets.findBySource(AssetKind.FILE, "fc").orElseThrow();
        assertThat(row.status()).isEqualTo(AssetStatus.DELETED);
        assertThat(row.extraJson()).contains("\"orphan\":true");
        assertThat(catalog.list("ada", "FILE", null, null, null, "DELETED", null, 1, 50).items())
                .extracting(i -> i.sourceId()).contains("fc");
        assertThat(catalog.list("ada", "FILE", null, null, null, "ORPHAN", null, 1, 50).items())
                .extracting(i -> i.sourceId()).contains("fc");

        UserStore failing = mock(UserStore.class);
        when(failing.findById(anyString())).thenAnswer(inv -> users.findById(inv.getArgument(0)));
        when(failing.listUsers()).thenThrow(new IllegalStateException("users down"));
        AssetSyncService broken = new AssetSyncService(assets, syncStore, sources(), failing,
                new PgAssetReconcileTx(jdbc));
        AssetCatalogService readable = catalog(broken, users, fileAccess());
        syncStore.save(new AssetSyncState(t, t.minusSeconds(120), null));

        assertThat(readable.list("ada", "FILE", null, null, null, null, null, 1, 50).items())
                .extracting(i -> i.sourceId()).contains("fc");
        assertThat(readable.summary("ada").lastError()).startsWith("RECONCILE_FAILED:");
        assertThat(readable.summary("bob").lastError()).isEqualTo("RECONCILE_FAILED");
        assertThat(readable.summary("ada").lastError()).doesNotContain("users down");
        assertThat(readable.list("ada", "FILE", null, null, null, null, null, 1, 50).total()).isPositive();
    }

    private AssetSources sources() {
        return new AssetSources(files, agents, members, skills, projects, projectItems,
                folders, glossary, knowledge, facts, summaries);
    }

    private FileService fileAccess() {
        FileFolderStore fileFolders = new PgFileFolderStore(jdbc);
        return new FileService(files, agents, members, mock(TaskStore.class), mock(TaskAgentStore.class), users,
                mock(FileStorageService.class), fileFolders, tmp.resolve("files").toString(), 1);
    }

    private AssetCatalogService catalog(AssetSyncService syncService, UserStore userStore, FileService fileAccess) {
        AgentPermissions agentAccess = mock(AgentPermissions.class);
        when(agentAccess.permits(anyString(), any(Agent.class), anyString())).thenAnswer(inv -> {
            Agent a = inv.getArgument(1);
            String user = inv.getArgument(0);
            if (a == null) {
                return false;
            }
            return user.equals(a.owner()) || members.members(a.id()).stream().anyMatch(m -> user.equals(m.username()));
        });
        SkillPermissions skillAccess = mock(SkillPermissions.class);
        when(skillAccess.permits(anyString(), any(Skill.class), anyString())).thenAnswer(inv -> {
            Skill s = inv.getArgument(1);
            if (s == null) {
                return false;
            }
            String space = s.space();
            return space == null || !space.startsWith("personal:") || space.equals("personal:" + inv.getArgument(0));
        });
        KnowledgeBasePermissions knowledgeAccess = mock(KnowledgeBasePermissions.class);
        when(knowledgeAccess.permits(anyString(), anyString(), anyString())).thenReturn(true);
        CompanyMemoryService companyMemory = mock(CompanyMemoryService.class);
        when(companyMemory.canRead(anyString())).thenReturn(true);
        ProjectAccess projectAccess = mock(ProjectAccess.class);
        when(projectAccess.projectsOf(anyString())).thenReturn(List.of());
        when(projectAccess.visible(anyString(), anyString())).thenReturn(true);
        when(projectAccess.member(anyString(), anyString())).thenReturn(true);
        when(projectAccess.canReadMemories(anyString(), anyString())).thenReturn(true);
        when(projectAccess.canUse(anyString(), anyString())).thenReturn(true);
        com.superagent.glossary.GlossaryService glossaryAccess = mock(com.superagent.glossary.GlossaryService.class);
        when(glossaryAccess.canRead(org.mockito.ArgumentMatchers.nullable(String.class), anyString()))
                .thenAnswer(inv -> inv.getArgument(0) == null || projectAccess.member(inv.getArgument(0), inv.getArgument(1)));

        AssetAccess access = new AssetAccess(userStore, fileAccess, files, agents, agentAccess, skills, skillAccess,
                knowledge, knowledgeAccess, companyMemory, projectAccess, glossaryAccess);
        return new AssetCatalogService(assets, syncService, access, projects);
    }

    private static User user(String id, Set<String> roles, Instant t) {
        return new User(id, id, id, roles, true, "x", null, null, UserSource.LOCAL, t, t);
    }

    private static WorkFile file(String id, String name, String owner, String agentId, Instant t) {
        return new WorkFile(id, name, WorkFileKind.DOCUMENT, "text/markdown", 3, WorkFile.INTERNAL, id,
                owner, agentId, null, WorkFile.ORIGIN_UPLOAD, false, t, t, List.of(), WorkFile.TAGS_PENDING);
    }

    private static Agent agent(String id, String name, String owner, AgentKind kind, Instant t) {
        return new Agent(id, name, null, null, null, null, AgentStatus.ACTIVE, owner, kind, t, t);
    }

    private static Skill skill(String id, String name, String space, String category, String content, Instant t) {
        return new Skill(id, name, "何时用", category, content, space, true, false, "bob", "bob", t, t);
    }

    private static Project project(String id, String name, String owner, Instant t) {
        return new Project(id, name, "", owner, ProjectStatus.ACTIVE, t, t, null);
    }

    private static MemoryFact fact(String id, MemoryScope scope, String scopeId, Instant t) {
        return new MemoryFact(id, scope, scopeId, "note", "记住", MemoryFact.Status.ACTIVE, "chat:s1", 1.0, false,
                "bob", null, t, t, null, 0);
    }

    private static String workTypeText() {
        return """
                ---
                worktype: 1
                steps:
                  - key: write
                    name: 写
                    action: WRITE
                ---
                ## 这类工作是什么
                写一份方案。
                """;
    }
}
