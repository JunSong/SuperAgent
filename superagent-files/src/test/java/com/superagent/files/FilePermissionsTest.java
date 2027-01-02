package com.superagent.files;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentMember;
import com.superagent.core.agent.AgentMemberStore;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.file.WorkFile;
import com.superagent.core.file.WorkFileKind;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.permission.PermissionProviderConfig;
import com.superagent.core.permission.PermissionProviderStore;
import com.superagent.core.permission.PermissionRule;
import com.superagent.core.permission.PermissionRuleStore;
import com.superagent.core.permission.Subject;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectItemKind;
import com.superagent.core.tenant.TenantContext;
import com.superagent.permission.PermissionService;
import com.superagent.permission.ResourceTypeRegistry;
import com.superagent.permission.SubjectResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ada owns agent "dev" and shared it with bob; carl is an outsider; file f1 is ada's through dev, f2 bob's own,
 * f3 sits in a project cat is in, f4 is carl's.
 */
class FilePermissionsTest {

    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    private final Map<String, WorkFile> rows = new LinkedHashMap<>();
    private final Map<String, PermissionRule> rules = new LinkedHashMap<>();
    private PermissionService permissions;
    private FilePermissions access;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        rows.put("f1", file("f1", "ada", "dev"));
        rows.put("f2", file("f2", "bob", null));
        rows.put("f3", file("f3", "ada", null));
        rows.put("f4", file("f4", "carl", null));
        WorkFileStore store = mock(WorkFileStore.class);
        when(store.find(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(i -> Optional.ofNullable(rows.get(i.getArgument(0))));
        when(store.listAll()).thenAnswer(i -> rows.values().stream().filter(f -> !f.deleted()).toList());
        when(store.listDeleted()).thenAnswer(i -> rows.values().stream().filter(WorkFile::deleted).toList());
        when(store.findAll(org.mockito.ArgumentMatchers.any())).thenCallRealMethod();
        when(store.reachable(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenCallRealMethod();
        AgentStore agents = mock(AgentStore.class);
        Agent dev = new Agent("dev", "dev", null, null, null, null, AgentStatus.ACTIVE, "ada", AgentKind.STANDARD,
                NOW, NOW);
        Agent gone = new Agent("gone", "gone", null, null, null, null, AgentStatus.DELETED, "carl", AgentKind.STANDARD,
                NOW, NOW);
        when(agents.find("dev")).thenReturn(Optional.of(dev));
        when(agents.find("gone")).thenReturn(Optional.of(gone));
        when(agents.list()).thenReturn(List.of(dev, gone));
        AgentMemberStore members = mock(AgentMemberStore.class);
        when(members.members(org.mockito.ArgumentMatchers.anyString())).thenReturn(List.of());
        when(members.members("dev")).thenReturn(List.of(new AgentMember("dev", "bob", "ada", true, NOW, NOW)));
        when(members.agentsOf("bob")).thenReturn(List.of("dev"));
        ProjectAccess projects = mock(ProjectAccess.class);
        when(projects.visibleThroughProject(ProjectItemKind.FILE, "f3", "cat")).thenReturn(true);
        when(projects.filesThroughProjects("cat")).thenReturn(Set.of("f3"));

        access = new FilePermissions(store, agents, members);
        access.useProjects(projects);
        ResourceTypeRegistry types = new ResourceTypeRegistry();
        types.register(access.fileResourceType());
        permissions = new PermissionService(types, new PermissionRuleStore() {
            @Override public List<PermissionRule> list() { return List.copyOf(rules.values()); }
            @Override public Optional<PermissionRule> find(String id) { return Optional.ofNullable(rules.get(id)); }
            @Override public PermissionRule save(PermissionRule r) { rules.put(r.id(), r); return r; }
            @Override public void delete(String id) { rules.remove(id); }
        }, new PermissionProviderStore() {
            @Override public Optional<PermissionProviderConfig> find() { return Optional.empty(); }
            @Override public PermissionProviderConfig save(PermissionProviderConfig c) { return c; }
        });
        SubjectResolver subjects = mock(SubjectResolver.class);
        when(subjects.resolve("ada")).thenReturn(new Subject("ada", Set.of("USER"), Set.of()));
        when(subjects.resolve("bob")).thenReturn(new Subject("bob", Set.of("USER"), Set.of("d1")));
        when(subjects.resolve("cat")).thenReturn(new Subject("cat", Set.of("USER"), Set.of()));
        when(subjects.resolve("dan")).thenReturn(new Subject("dan", Set.of("ADMIN"), Set.of()));
        access.useEngine(permissions, subjects);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static WorkFile file(String id, String owner, String agentId) {
        return new WorkFile(id, id + ".md", WorkFileKind.DOCUMENT, "text/markdown", 1, "local", id, owner, agentId,
                null, WorkFile.ORIGIN_CHAT, false, NOW, NOW, List.of(), WorkFile.TAGS_PENDING);
    }

    private void rule(String id, String action, String fileId, String subjectType, String subjectId, String effect) {
        rules.put(id, new PermissionRule(id, "acme", FilePermissions.TYPE, action, fileId, subjectType, subjectId,
                effect, "ada", NOW, NOW));
        permissions.invalidate("acme");
    }

    @Test
    void byDefaultTheInstructionGiverAndAgentOwnerManageAndTheOthersRead() {
        assertThat(access.relation("ada", rows.get("f1"))).isEqualTo(FilePermissions.OWNER);
        assertThat(access.relation("bob", rows.get("f1"))).isEqualTo(FilePermissions.AGENT_USER);
        assertThat(access.relation("cat", rows.get("f3"))).isEqualTo(FilePermissions.PROJECT);

        assertThat(access.permits("ada", rows.get("f1"), FilePermissions.MANAGE)).isTrue();
        assertThat(access.permits("bob", rows.get("f1"), FilePermissions.READ)).isTrue();
        assertThat(access.permits("bob", rows.get("f1"), FilePermissions.MANAGE)).isFalse();
        assertThat(access.permits("cat", rows.get("f3"), FilePermissions.READ)).isTrue();
        assertThat(access.permits("cat", rows.get("f3"), FilePermissions.MANAGE)).isFalse();
        assertThat(access.permits("dan", rows.get("f1"), FilePermissions.READ)).isFalse(); // not shared with admins
        assertThat(access.permits("bob", rows.get("f4"), FilePermissions.READ)).isFalse();
    }

    @Test
    void rulesOnlyNarrowWhatTheRelationAllows() {
        // Department d1 may not read f1: bob loses access, ada keeps it.
        rule("r1", FilePermissions.READ, "f1", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.DENY);
        assertThat(access.permits("bob", rows.get("f1"), FilePermissions.READ)).isFalse();
        assertThat(access.permits("bob", rows.get("f2"), FilePermissions.READ)).isTrue();
        assertThat(access.permits("ada", rows.get("f1"), FilePermissions.READ)).isTrue();

        // An allow can't hand carl someone else's file, nor hand bob management.
        rule("r2", "*", "*", PermissionRule.SUBJECT_ALL, null, PermissionRule.ALLOW);
        assertThat(access.permits("bob", rows.get("f4"), FilePermissions.READ)).isFalse();
        assertThat(access.permits("bob", rows.get("f1"), FilePermissions.MANAGE)).isFalse();
    }

    @Test
    void allOfAPersonsFilesAreTheOnesAllowedOneByOne() {
        rows.put("f5", file("f5", "bob", "gone"));
        rows.put("t1", file("t1", "ada", "dev").markDeleted(NOW));
        rows.put("t2", file("t2", "carl", null).markDeleted(NOW));
        assertSameOneByOne();
        assertThat(access.visible("bob").readable()).containsExactlyInAnyOrder("f1", "f2", "f5");
        assertThat(access.visible("bob").trashed()).containsExactly("t1");

        rule("r1", FilePermissions.READ, "f1", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.DENY);
        rule("r2", "*", "*", PermissionRule.SUBJECT_ALL, null, PermissionRule.ALLOW);
        assertSameOneByOne();
        assertThat(access.visible("bob").readable()).containsExactlyInAnyOrder("f2", "f5");
    }

    private void assertSameOneByOne() {
        for (String user : List.of("ada", "bob", "cat", "carl", "dan")) {
            FilePermissions.Visible all = access.visible(user);
            assertThat(all).as(user).isEqualTo(access.visible(user, rows.values()));
            assertThat(all.readable()).as(user).isEqualTo(rows.values().stream().filter(f -> !f.deleted())
                    .filter(f -> access.permits(user, f, FilePermissions.READ)).map(WorkFile::id)
                    .collect(java.util.stream.Collectors.toSet()));
            assertThat(all.trashed()).as(user).isEqualTo(rows.values().stream().filter(WorkFile::deleted)
                    .filter(f -> access.relation(user, f) != null).map(WorkFile::id)
                    .collect(java.util.stream.Collectors.toSet()));
        }
    }
}
