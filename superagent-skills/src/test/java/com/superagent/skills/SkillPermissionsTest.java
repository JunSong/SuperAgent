package com.superagent.skills;

import com.superagent.api.skill.SkillRequest;
import com.superagent.core.permission.PermissionProviderConfig;
import com.superagent.core.permission.PermissionProviderStore;
import com.superagent.core.permission.PermissionRule;
import com.superagent.core.permission.PermissionRuleStore;
import com.superagent.core.permission.Subject;
import com.superagent.core.skill.Skill;
import com.superagent.core.skill.SkillStore;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserSource;
import com.superagent.core.user.UserStore;
import com.superagent.permission.PermissionService;
import com.superagent.permission.ResourceTypeRegistry;
import com.superagent.permission.SubjectResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A personal skill of bob's and a company skill: by default bob's is his own, the company's is read by all and edited by root. */
class SkillPermissionsTest {

    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    private static final class InMemorySkills implements SkillStore {
        final Map<String, Skill> rows = new LinkedHashMap<>();
        final Map<String, List<String>> bindings = new HashMap<>();
        @Override public List<Skill> list() { return new ArrayList<>(rows.values()); }
        @Override public Optional<Skill> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public void save(Skill s) { rows.put(s.id(), s); }
        @Override public Optional<List<String>> binding(String type, String id) { return Optional.ofNullable(bindings.get(type + id)); }
        @Override public void bind(String type, String id, List<String> ids) { bindings.put(type + id, List.copyOf(ids)); }
    }

    private static final class InMemorySettings implements SystemSettingStore {
        final Map<String, String> rows = new LinkedHashMap<>();
        @Override public Map<String, String> all() { return new LinkedHashMap<>(rows); }
        @Override public void put(String key, String value) { rows.put(key, value); }
    }

    private static final class Users implements UserStore {
        @Override public List<User> listUsers() { return List.of(); }
        @Override public Optional<User> findById(String id) { return findByUsername(id); }
        @Override public Optional<User> findByUsername(String name) {
            return Optional.of(new User(name, name, name, "root".equals(name) ? Set.of("ADMIN") : Set.of("USER"), true,
                    null, null, null, UserSource.LOCAL, NOW, NOW));
        }
        @Override public Optional<User> findByPhone(String phone) { return Optional.empty(); }
        @Override public Optional<User> findByExternalId(String id) { return Optional.empty(); }
        @Override public User save(User u) { return u; }
        @Override public void delete(String id) { }
    }

    @TempDir
    Path tmp;

    private final InMemorySkills store = new InMemorySkills();
    private final Map<String, PermissionRule> rules = new LinkedHashMap<>();
    private PermissionService permissions;
    private SkillService skills;
    private SkillPermissions access;
    private String mine;
    private String company;

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        access = new SkillPermissions(store, new Users());
        ResourceTypeRegistry types = new ResourceTypeRegistry();
        types.register(access.skillResourceType());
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
        when(subjects.resolve("root")).thenReturn(new Subject("root", Set.of("ADMIN"), Set.of()));
        when(subjects.resolve("bob")).thenReturn(new Subject("bob", Set.of("USER"), Set.of()));
        when(subjects.resolve("dan")).thenReturn(new Subject("dan", Set.of("USER"), Set.of("d1")));
        access.useEngine(permissions, subjects);
        skills = new SkillService(store, new InMemorySettings(), new Users(), tmp.resolve("skills").toString());
        skills.setAccess(access);
        mine = skills.create(new SkillRequest("周报", null, null, "只写结果", true, null), "bob").id();
        company = skills.create(new SkillRequest("制度", null, null, "只写人话", true, "company"), "root").id();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void rule(String id, String action, String skillId, String subjectType, String subjectId, String effect) {
        rules.put(id, new PermissionRule(id, "acme", SkillPermissions.TYPE, action, skillId, subjectType, subjectId,
                effect, "root", NOW, NOW));
        permissions.invalidate("acme");
    }

    @Test
    void byDefaultPersonalSkillsAreTheirOwnersAndCompanySkillsAreManagedByAdmins() {
        assertThat(skills.list("bob")).extracting(d -> d.id(), d -> d.canWrite())
                .containsExactly(org.assertj.core.groups.Tuple.tuple(mine, true), org.assertj.core.groups.Tuple.tuple(company, false));
        assertThat(skills.list("dan")).extracting(d -> d.id()).containsExactly(company);
        assertThat(skills.list("root")).extracting(d -> d.id()).as("an admin doesn't see others' personal skills")
                .containsExactly(company);
        assertThat(skills.get(company, "root").canWrite()).isTrue();
        assertThatThrownBy(() -> skills.get(mine, "dan")).isInstanceOf(SkillNotFoundException.class);
        assertThatThrownBy(() -> skills.update(company, new SkillRequest("改名", null, null, null, null, null), "bob"))
                .isInstanceOf(SkillForbiddenException.class);
        assertThatThrownBy(() -> skills.create(new SkillRequest("x", null, null, "c", true, "company"), "bob"))
                .isInstanceOf(SkillForbiddenException.class);
    }

    @Test
    void rulesOnlyNarrowAndNeverReachBeyondTheRelation() {
        // Department d1 may no longer read the company skill: dan sees nothing, bob still does.
        rule("r1", SkillPermissions.VIEW, company, PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.DENY);
        assertThat(skills.list("dan")).isEmpty();
        assertThatThrownBy(() -> skills.get(company, "dan")).isInstanceOf(SkillForbiddenException.class);
        assertThat(skills.get(company, "bob").name()).isEqualTo("制度");

        // Even an administrator may be kept from managing company skills (and so from creating them).
        rule("r2", SkillPermissions.MANAGE, "*", PermissionRule.SUBJECT_ROLE, "ADMIN", PermissionRule.DENY);
        assertThat(skills.list("root").stream().filter(d -> d.id().equals(company)).findFirst().orElseThrow().canWrite())
                .isFalse();
        assertThatThrownBy(() -> skills.create(new SkillRequest("x", null, null, "c", true, "company"), "root"))
                .isInstanceOf(SkillForbiddenException.class);
        assertThat(skills.update(mine, new SkillRequest("周报 2", null, null, null, null, null), "bob").name())
                .isEqualTo("周报 2");

        // An allow can't hand dan bob's personal skill, nor let bob edit the company's.
        rule("r3", "*", "*", PermissionRule.SUBJECT_ALL, null, PermissionRule.ALLOW);
        assertThatThrownBy(() -> skills.get(mine, "dan")).isInstanceOf(SkillNotFoundException.class);
        assertThatThrownBy(() -> skills.update(company, new SkillRequest("改名", null, null, null, null, null), "bob"))
                .isInstanceOf(SkillForbiddenException.class);
    }

    @Test
    void aWholeListIsPermittedAsOneByOne() {
        assertThat(access.permitted("bob", store.list(), SkillPermissions.VIEW)).containsExactlyInAnyOrder(mine, company);
        assertSameOneByOne();
        rule("r1", SkillPermissions.VIEW, company, PermissionRule.SUBJECT_DEPARTMENT, "d1", PermissionRule.DENY);
        rule("r2", "*", "*", PermissionRule.SUBJECT_ROLE, "ADMIN", PermissionRule.ALLOW);
        assertThat(access.permitted("dan", store.list(), SkillPermissions.VIEW)).isEmpty();
        assertSameOneByOne();
    }

    private void assertSameOneByOne() {
        for (String user : List.of("bob", "dan", "root")) {
            for (String action : List.of(SkillPermissions.VIEW, SkillPermissions.MANAGE)) {
                assertThat(access.permitted(user, store.list(), action)).as(user + " " + action)
                        .isEqualTo(store.list().stream().filter(s -> access.permits(user, s, action)).map(Skill::id)
                                .collect(java.util.stream.Collectors.toSet()));
            }
        }
    }
}
