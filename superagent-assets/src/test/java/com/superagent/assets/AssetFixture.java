package com.superagent.assets;

import com.superagent.agent.AgentPermissions;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.asset.AssetStore;
import com.superagent.core.asset.AssetSyncStore;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileKind;
import com.superagent.core.memory.MemoryFact;
import com.superagent.core.memory.MemoryScope;
import com.superagent.core.project.Project;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectStatus;
import com.superagent.core.task.TaskAgentStore;
import com.superagent.core.task.TaskStore;
import com.superagent.core.user.User;
import com.superagent.core.user.UserSource;
import com.superagent.files.FileService;
import com.superagent.files.FileStorageService;
import com.superagent.glossary.GlossaryService;
import com.superagent.knowledge.KnowledgeBasePermissions;
import com.superagent.platform.memory.CompanyMemoryService;
import com.superagent.skills.SkillPermissions;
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
import com.superagent.storage.jdbc.PgUserStore;
import com.superagent.storage.jdbc.PgWorkFileStore;
import org.mockito.stubbing.Answer;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** One server instance's ledger on a real database: its own stores over the given connection pool. */
final class AssetFixture {

    final JdbcTemplate jdbc;
    final PgWorkFileStore files;
    final PgAgentStore agents;
    final PgAgentMemberStore members;
    final PgSkillStore skills;
    final PgProjectStore projects;
    final PgProjectFolderStore folders;
    final PgGlossaryStore glossary;
    final PgMemoryFactStore facts;
    final PgUserStore users;
    final PgAssetStore assets;
    final PgAssetSyncStore syncStore;
    private final AssetSources sources;

    AssetFixture(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        files = new PgWorkFileStore(jdbc);
        agents = new PgAgentStore(jdbc);
        members = new PgAgentMemberStore(jdbc);
        skills = new PgSkillStore(jdbc);
        projects = new PgProjectStore(jdbc);
        folders = new PgProjectFolderStore(jdbc);
        glossary = new PgGlossaryStore(jdbc);
        facts = new PgMemoryFactStore(jdbc);
        users = new PgUserStore(jdbc);
        assets = new PgAssetStore(jdbc);
        syncStore = new PgAssetSyncStore(jdbc);
        sources = new AssetSources(files, agents, members, skills, projects, new PgProjectItemStore(jdbc), folders,
                glossary, new PgKnowledgeBaseStore(jdbc), facts, new PgMemorySummaryStore(jdbc));
    }

    /** ada administers the company; bob and carl work in it. */
    AssetFixture withPeople() {
        Instant t = Instant.parse("2027-01-01T00:00:00Z");
        users.save(user("ada", Set.of("ADMIN", "USER"), t));
        users.save(user("bob", Set.of("USER"), t));
        users.save(user("carl", Set.of("USER"), t));
        return this;
    }

    AssetSyncService sync() {
        return sync(assets, syncStore);
    }

    AssetSyncService sync(AssetStore ledger, AssetSyncStore state) {
        return new AssetSyncService(ledger, state, sources, users, new PgAssetReconcileTx(jdbc));
    }

    /** Projects as {@code "project/user"} pairs: who may view one, and who may also work in it. */
    static ProjectAccess projects(Set<String> view, Set<String> use) {
        ProjectAccess access = mock(ProjectAccess.class);
        when(access.visible(anyString(), anyString()))
                .thenAnswer(i -> view.contains(i.getArgument(0) + "/" + i.getArgument(1)));
        when(access.visibleAmong(any(), anyString())).thenCallRealMethod();
        Answer<Boolean> works = i -> use.contains(i.getArgument(0) + "/" + i.getArgument(1));
        when(access.member(anyString(), anyString())).thenAnswer(works);
        when(access.canUse(anyString(), anyString())).thenAnswer(works);
        when(access.canReadMemories(anyString(), anyString())).thenAnswer(works);
        return access;
    }

    AssetCatalogService catalog(AssetSyncService sync, ProjectAccess projectAccess) {
        FileService fileAccess = new FileService(files, agents, members, mock(TaskStore.class),
                mock(TaskAgentStore.class), users, mock(FileStorageService.class), new PgFileFolderStore(jdbc),
                System.getProperty("java.io.tmpdir"), 1);
        KnowledgeBasePermissions knowledgeAccess = mock(KnowledgeBasePermissions.class);
        when(knowledgeAccess.permits(anyString(), anyString(), anyString())).thenReturn(true);
        CompanyMemoryService companyMemory = mock(CompanyMemoryService.class);
        when(companyMemory.canRead(anyString())).thenReturn(true);
        GlossaryService glossaryAccess = mock(GlossaryService.class);
        when(glossaryAccess.canRead(nullable(String.class), anyString())).thenAnswer(i -> i.getArgument(0) == null
                || projectAccess.member(i.getArgument(0), i.getArgument(1)));
        AssetAccess access = new AssetAccess(users, fileAccess, files, agents, new AgentPermissions(agents, members), skills,
                new SkillPermissions(skills, users), new PgKnowledgeBaseStore(jdbc), knowledgeAccess, companyMemory, projectAccess, glossaryAccess);
        return new AssetCatalogService(assets, sync, access, projects);
    }

    static User user(String id, Set<String> roles, Instant t) {
        return new User(id, id, id, roles, true, "x", null, null, UserSource.LOCAL, t, t);
    }

    static WorkFile file(String id, String name, String owner, String agentId, Instant t) {
        return new WorkFile(id, name, WorkFileKind.DOCUMENT, "text/markdown", 3, WorkFile.INTERNAL, id, owner,
                agentId, null, WorkFile.ORIGIN_UPLOAD, false, t, t, List.of(), WorkFile.TAGS_PENDING);
    }

    static Agent agent(String id, String owner, AgentStatus status, Instant t) {
        return new Agent(id, id, null, null, null, null, status, owner, AgentKind.STANDARD, t, t);
    }

    static Project project(String id, String name, String owner, Instant t) {
        return new Project(id, name, "", owner, ProjectStatus.ACTIVE, t, t, null);
    }

    static MemoryFact fact(String id, MemoryScope scope, String scopeId, Instant t) {
        return new MemoryFact(id, scope, scopeId, "note", "记住", MemoryFact.Status.ACTIVE, "chat:s1", 1.0, false,
                "bob", null, t, t, null, 0);
    }
}
