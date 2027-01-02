package com.superagent.project;

import com.superagent.core.agent.AgentStore;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.error.NotFoundException;
import com.superagent.core.file.WorkFileStore;
import com.superagent.core.permission.PermissionProviderConfig;
import com.superagent.core.permission.PermissionProviderStore;
import com.superagent.core.permission.PermissionRule;
import com.superagent.core.permission.PermissionRuleStore;
import com.superagent.core.permission.Subject;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.UserStore;
import com.superagent.permission.PermissionService;
import com.superagent.permission.ResourceTypeRegistry;
import com.superagent.permission.SubjectResolver;
import com.superagent.storage.jdbc.PgProjectContextStore;
import com.superagent.storage.jdbc.PgProjectFolderStore;
import com.superagent.storage.jdbc.PgProjectItemStore;
import com.superagent.storage.jdbc.PgProjectStore;
import com.superagent.storage.jdbc.PgTestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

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

/** Projects decided by the company's permissions: the old behaviour by default, rules narrow it or add viewers. */
class ProjectPermissionsTest {

    private static final Instant NOW = Instant.parse("2026-12-19T10:00:00Z");

    private final Map<String, PermissionRule> rules = new LinkedHashMap<>();
    private final Map<String, List<String>> departments = new LinkedHashMap<>();
    private PermissionService permissions;
    private ProjectService service;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        JdbcTemplate jdbc = PgTestDb.fresh("projperm");
        PgProjectStore store = new PgProjectStore(jdbc);
        UserStore users = mock(UserStore.class);
        when(users.findByUsername(org.mockito.ArgumentMatchers.anyString())).thenAnswer(inv -> {
            String u = inv.getArgument(0);
            return List.of("ada", "bob", "cat", "dan").contains(u)
                    ? Optional.of(new com.superagent.core.user.User(u, u, u, Set.of("USER"), true, null, null, null,
                    null, NOW, NOW)) : Optional.empty();
        });
        service = new ProjectService(store, new PgProjectItemStore(jdbc), new PgProjectContextStore(jdbc),
                new PgProjectFolderStore(jdbc), mock(WorkFileStore.class), mock(AgentStore.class), users,
                new com.superagent.storage.jdbc.PgMemoryFactStore(jdbc),
                new com.superagent.storage.jdbc.PgMemoryEventStore(jdbc));
        var visibility = new com.superagent.core.project.ProjectDepartmentStore() {
            @Override public List<String> list(String projectId) { return departments.getOrDefault(projectId, List.of()); }
            @Override public Map<String, List<String>> all() { return departments; }
            @Override public void save(String projectId, List<String> ids) { departments.put(projectId, ids); }
            @Override public void deleteByProject(String projectId) { departments.remove(projectId); }
        };
        ProjectPermissions relations = new ProjectPermissions(store);
        relations.setVisibility(visibility);
        ResourceTypeRegistry types = new ResourceTypeRegistry();
        types.register(relations.projectResourceType());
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
        when(subjects.resolve("cat")).thenReturn(new Subject("cat", Set.of("USER"), Set.of("d2")));
        when(subjects.resolve("dan")).thenReturn(new Subject("dan", Set.of("ADMIN"), Set.of()));
        service.setPermissions(permissions, subjects);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void rule(String id, String action, String projectId, String subjectType, String subjectId, String effect) {
        rules.put(id, new PermissionRule(id, "acme", ProjectPermissions.TYPE, action, projectId, subjectType, subjectId,
                effect, "ada", NOW, NOW));
        permissions.invalidate("acme");
    }

    @Test
    void byDefaultOwnersManageMembersUseAndDepartmentsView() {
        String pid = service.create("ada", "看板", null).id();
        service.addMembers(pid, "ada", List.of("bob"));
        departments.put(pid, List.of("d2"));

        assertThat(service.get(pid, "bob").name()).isEqualTo("看板");
        service.addMemory(pid, "bob", new com.superagent.api.project.ProjectRequests.Memory("用两位小数", null));
        assertThatThrownBy(() -> service.update(pid, "bob", "x", null)).isInstanceOf(ForbiddenException.class);

        assertThat(service.get(pid, "cat").name()).isEqualTo("看板"); // through department d2
        assertThatThrownBy(() -> service.brief(pid, "cat")).isInstanceOf(NotFoundException.class);
        assertThat(service.list("cat")).extracting(p -> p.id()).containsExactly(pid);
        assertSameOneByOne(pid, service.create("bob", "别的", null).id());

        assertThatThrownBy(() -> service.get(pid, "dan")).as("an admin isn't a member")
                .isInstanceOf(NotFoundException.class);
        assertThat(service.list("dan")).isEmpty();
    }

    @Test
    void rulesNarrowWhatMembersMayDoAndCanAddViewers() {
        String pid = service.create("ada", "看板", null).id();
        service.addMembers(pid, "ada", List.of("bob"));

        // Members of department d1 may look but not work in it.
        rule("r1", ProjectPermissions.USE, pid, PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.DENY);
        assertThat(service.get(pid, "bob").name()).isEqualTo("看板");
        assertThatThrownBy(() -> service.brief(pid, "bob")).isInstanceOf(ForbiddenException.class);

        // The owner can be kept from managing (not from viewing) a project by a rule.
        rule("r2", ProjectPermissions.MANAGE, "*", PermissionRule.SUBJECT_USER, "ada", PermissionRule.DENY);
        assertThatThrownBy(() -> service.update(pid, "ada", "x", null)).isInstanceOf(ForbiddenException.class);
        assertThat(service.brief(pid, "ada")).isNotNull();

        // A rule may let admins view every project — but not work in it: use still needs membership.
        rule("r3", ProjectPermissions.VIEW, "*", PermissionRule.SUBJECT_ROLE, "ADMIN", PermissionRule.ALLOW);
        assertThat(service.get(pid, "dan").name()).isEqualTo("看板");
        assertThat(service.list("dan")).extracting(p -> p.id()).containsExactly(pid);
        assertThatThrownBy(() -> service.brief(pid, "dan")).isInstanceOf(NotFoundException.class);
        rule("r4", ProjectPermissions.USE, "*", PermissionRule.SUBJECT_ROLE, "ADMIN", PermissionRule.ALLOW);
        assertThatThrownBy(() -> service.brief(pid, "dan")).as("membership is a fact, not a rule")
                .isInstanceOf(NotFoundException.class);

        // A deny on view hides the project even from a member.
        rule("r5", ProjectPermissions.VIEW, pid, PermissionRule.SUBJECT_USER, "bob", PermissionRule.DENY);
        assertThatThrownBy(() -> service.get(pid, "bob")).isInstanceOf(NotFoundException.class);
        assertThat(service.list("bob")).isEmpty();
        assertSameOneByOne(pid, service.create("ada", "别的", null).id());
    }

    private void assertSameOneByOne(String... projectIds) {
        List<String> ids = List.of(projectIds);
        for (String user : List.of("ada", "bob", "cat", "dan")) {
            assertThat(service.visibleAmong(ids, user)).as(user).isEqualTo(ids.stream()
                    .filter(id -> service.visible(id, user)).collect(java.util.stream.Collectors.toSet()));
        }
    }
}
