package com.superagent.agent;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentMember;
import com.superagent.core.agent.AgentMemberStore;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.permission.PermissionProviderConfig;
import com.superagent.core.permission.PermissionProviderStore;
import com.superagent.core.permission.PermissionRule;
import com.superagent.core.permission.PermissionRuleStore;
import com.superagent.core.permission.Subject;
import com.superagent.core.project.ProjectAccess;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ada owns "a1" and her SuperAgent "s1"; bob collaborates on a1; cat shares a1's project; dan is an admin. */
class AgentPermissionsTest {

    private static final Instant NOW = Instant.parse("2026-12-19T10:00:00Z");

    private final Map<String, Agent> rows = new LinkedHashMap<>();
    private final Map<String, PermissionRule> rules = new LinkedHashMap<>();
    private PermissionService permissions;
    private AgentService agents;
    private AgentPermissions access;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        rows.put("a1", new Agent("a1", "助手", null, null, null, null, AgentStatus.ACTIVE, "ada", AgentKind.STANDARD, NOW, NOW));
        rows.put("s1", new Agent("s1", "SuperAgent", null, null, null, null, AgentStatus.ACTIVE, "ada", AgentKind.SUPER, NOW, NOW));
        AgentStore store = new AgentStore() {
            @Override public Agent create(Agent a) { rows.put(a.id(), a); return a; }
            @Override public Optional<Agent> find(String id) { return Optional.ofNullable(rows.get(id)); }
            @Override public List<Agent> list() { return List.copyOf(rows.values()); }
            @Override public void update(Agent a) { rows.put(a.id(), a); }
        };
        AgentMemberStore members = mock(AgentMemberStore.class);
        when(members.members(org.mockito.ArgumentMatchers.anyString())).thenReturn(List.of());
        when(members.members("a1")).thenReturn(List.of(new AgentMember("a1", "bob", "ada", true, NOW, NOW)));
        when(members.agentsOf("bob")).thenReturn(List.of("a1"));
        ProjectAccess projects = mock(ProjectAccess.class);
        when(projects.sharesProject("a1", "cat")).thenReturn(true);
        when(projects.agentsThroughProjects("cat")).thenReturn(List.of("a1"));

        access = new AgentPermissions(store, members);
        ResourceTypeRegistry types = new ResourceTypeRegistry();
        types.register(access.agentResourceType());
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

        agents = new AgentService(store, null, null, null, members, null, null, null);
        agents.setAccess(access);
        agents.setProjects(projects);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void rule(String id, String action, String agentId, String subjectType, String subjectId, String effect) {
        rules.put(id, new PermissionRule(id, "acme", AgentPermissions.TYPE, action, agentId, subjectType, subjectId,
                effect, "ada", NOW, NOW));
        permissions.invalidate("acme");
    }

    @Test
    void byDefaultTheOwnerManagesAndCollaboratorsAndProjectMembersUse() {
        assertThat(agents.require("a1", "ada").id()).isEqualTo("a1");
        assertThat(agents.requireViewer("a1", "bob").id()).isEqualTo("a1");
        assertThat(agents.requireViewer("a1", "cat").id()).isEqualTo("a1");
        assertThatThrownBy(() -> agents.require("a1", "bob")).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> agents.requireViewer("a1", "dan")).as("an admin isn't a collaborator")
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void rulesOnlyNarrowAndNeverReachTheSuperAgent() {
        // Department d1 may no longer use a1: bob still sees it exists (403), and leaves his sidebar list.
        rule("r1", AgentPermissions.USE, "a1", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.DENY);
        assertThatThrownBy(() -> agents.requireViewer("a1", "bob")).isInstanceOf(ForbiddenException.class);
        assertThat(agents.requireViewer("a1", "cat").id()).isEqualTo("a1");

        // An allow can't hand an admin someone else's agent.
        rule("r2", "*", "*", PermissionRule.SUBJECT_ROLE, "ADMIN", PermissionRule.ALLOW);
        assertThatThrownBy(() -> agents.requireViewer("a1", "dan")).isInstanceOf(NotFoundException.class);

        // Nobody may manage any agent: ada can't edit a1, but her own SuperAgent stays hers.
        rule("r3", AgentPermissions.MANAGE, "*", PermissionRule.SUBJECT_ALL, null, PermissionRule.DENY);
        assertThatThrownBy(() -> agents.require("a1", "ada")).isInstanceOf(ForbiddenException.class);
        assertThat(agents.require("s1", "ada").id()).isEqualTo("s1");
    }

    @Test
    void aWholeListIsPermittedAsOneByOne() {
        rows.put("a2", new Agent("a2", "旧", null, null, null, null, AgentStatus.DELETED, "ada", AgentKind.STANDARD, NOW, NOW));
        assertThat(access.permitted("ada", rows.values(), AgentPermissions.USE)).containsExactlyInAnyOrder("a1", "s1");
        assertSameOneByOne();
        rule("r1", AgentPermissions.USE, "*", PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.DENY);
        rule("r2", "*", "*", PermissionRule.SUBJECT_ROLE, "ADMIN", PermissionRule.ALLOW);
        assertThat(access.permitted("bob", rows.values(), AgentPermissions.USE)).isEmpty();
        assertSameOneByOne();
    }

    private void assertSameOneByOne() {
        for (String user : List.of("ada", "bob", "cat", "dan")) {
            assertThat(access.permitted(user, rows.values(), AgentPermissions.USE)).as(user)
                    .isEqualTo(rows.values().stream().filter(a -> access.permits(user, a, AgentPermissions.USE))
                            .map(Agent::id).collect(java.util.stream.Collectors.toSet()));
        }
    }
}
