package com.superagent.assets;

import com.superagent.agent.AgentPermissions;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.asset.AssetKind;
import com.superagent.core.asset.AssetStatus;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileKind;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectStatus;
import com.superagent.core.skill.Skill;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserSource;
import com.superagent.files.FileService;
import com.superagent.knowledge.KnowledgeBasePermissions;
import com.superagent.platform.memory.CompanyMemoryService;
import com.superagent.skills.SkillPermissions;
import com.superagent.storage.jdbc.InCompany;
import com.superagent.storage.jdbc.PgAgentMemberStore;
import com.superagent.storage.jdbc.PgAgentStore;
import com.superagent.storage.jdbc.PgAssetStore;
import com.superagent.storage.jdbc.PgAssetSyncStore;
import com.superagent.storage.jdbc.PgGlossaryStore;
import com.superagent.storage.jdbc.PgKnowledgeBaseStore;
import com.superagent.storage.jdbc.PgMemoryFactStore;
import com.superagent.storage.jdbc.PgMemorySummaryStore;
import com.superagent.storage.jdbc.PgProjectItemStore;
import com.superagent.storage.jdbc.PgProjectStore;
import com.superagent.storage.jdbc.PgSkillStore;
import com.superagent.storage.jdbc.PgTestDb;
import com.superagent.storage.jdbc.PgUserStore;
import com.superagent.storage.jdbc.PgWorkFileStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(InCompany.class)
class AssetLedgerTest {

    private PgWorkFileStore files;
    private PgAgentStore agents;
    private PgSkillStore skills;
    private PgProjectStore projects;
    private PgAssetStore assets;
    private AssetSyncService sync;
    private AssetCatalogService catalog;
    private FileService fileAccess;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = PgTestDb.fresh("assets");
        files = new PgWorkFileStore(jdbc);
        agents = new PgAgentStore(jdbc);
        skills = new PgSkillStore(jdbc);
        projects = new PgProjectStore(jdbc);
        assets = new PgAssetStore(jdbc);
        PgUserStore users = new PgUserStore(jdbc);
        Instant t = Instant.parse("2027-01-01T00:00:00Z");
        users.save(user("ada", Set.of("ADMIN", "USER"), t));
        users.save(user("bob", Set.of("USER"), t));
        users.save(user("carl", Set.of("USER"), t));

        AssetSources sources = new AssetSources(files, agents, new PgAgentMemberStore(jdbc), skills,
                projects, new PgProjectItemStore(jdbc), new PgGlossaryStore(jdbc),
                new PgKnowledgeBaseStore(jdbc), new PgMemoryFactStore(jdbc), new PgMemorySummaryStore(jdbc));
        sync = new AssetSyncService(assets, new PgAssetSyncStore(jdbc), sources, users);

        fileAccess = mock(FileService.class);
        when(fileAccess.canRead(anyString(), anyString())).thenAnswer(inv -> {
            WorkFile f = files.find(inv.getArgument(0)).orElse(null);
            return f != null && !f.deleted() && inv.getArgument(1).equals(f.owner());
        });
        when(fileAccess.canSeeDeleted(anyString(), anyString())).thenAnswer(inv -> {
            WorkFile f = files.find(inv.getArgument(0)).orElse(null);
            return f != null && f.deleted() && inv.getArgument(1).equals(f.owner());
        });
        AgentPermissions agentAccess = mock(AgentPermissions.class);
        when(agentAccess.permits(anyString(), any(Agent.class), anyString())).thenAnswer(inv -> {
            Agent a = inv.getArgument(1);
            return a != null && inv.getArgument(0).equals(a.owner());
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

        AssetAccess access = new AssetAccess(users, fileAccess, files, agents, agentAccess, skills, skillAccess,
                new PgKnowledgeBaseStore(jdbc), knowledgeAccess, companyMemory);
        catalog = new AssetCatalogService(assets, sync, access, projects);
    }

    @Test
    void reconcileIsIdempotentAndFollowsRenameTrashAndPurge() {
        Instant t = Instant.parse("2027-01-01T01:00:00Z");
        files.save(file("f1", "方案", "bob", t));
        agents.create(agent("ag1", "写作", "bob", t));
        skills.save(skill("sk1", "文风", "personal:bob", "规范", "普通技能", t));
        skills.save(skill("wt1", "写方案", "company", "工作类型", workTypeText(), t));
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

        files.save(file("f1", "方案修订", "bob", t.plusSeconds(5)));
        sync.reconcile();
        assertThat(assets.findBySource(AssetKind.FILE, "f1")).get().extracting(i -> i.title()).isEqualTo("方案修订");

        files.save(file("f1", "方案修订", "bob", t).markDeleted(t.plusSeconds(9)));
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
        files.save(file("fb", "鲍勃的稿", "bob", t));
        files.save(file("fc", "卡尔的稿", "carl", t));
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

        TenantContext.run(InCompany.OTHER, () -> {
            assertThat(assets.list()).isEmpty();
        });
    }

    private static User user(String id, Set<String> roles, Instant t) {
        return new User(id, id, id, roles, true, "x", null, null, UserSource.LOCAL, t, t);
    }

    private static WorkFile file(String id, String name, String owner, Instant t) {
        return new WorkFile(id, name, WorkFileKind.DOCUMENT, "text/markdown", 3, WorkFile.INTERNAL, id,
                owner, null, null, WorkFile.ORIGIN_UPLOAD, false, t, t, List.of(), WorkFile.TAGS_PENDING);
    }

    private static Agent agent(String id, String name, String owner, Instant t) {
        return new Agent(id, name, null, null, null, null, AgentStatus.ACTIVE, owner, AgentKind.STANDARD, t, t);
    }

    private static Skill skill(String id, String name, String space, String category, String content, Instant t) {
        return new Skill(id, name, "何时用", category, content, space, true, false, "bob", "bob", t, t);
    }

    private static Project project(String id, String name, String owner, Instant t) {
        return new Project(id, name, "", owner, ProjectStatus.ACTIVE, t, t, null);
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
