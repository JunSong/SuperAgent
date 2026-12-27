package com.superagent.event.orgsync;

import com.superagent.core.org.Department;
import com.superagent.core.org.DepartmentMember;
import com.superagent.core.org.OrgStore;
import com.superagent.core.org.OrgSyncRun;
import com.superagent.core.org.OrgSyncRunStore;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserIdentity;
import com.superagent.core.user.UserIdentityStore;
import com.superagent.core.user.UserSource;
import com.superagent.core.user.UserStore;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.platform.org.OrgSuiteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** What one directory sync does: create, match and overwrite, disable the missing. */
class OrgSyncServiceTest {

    private final FakeOrg store = new FakeOrg();
    private final FakeUsers users = new FakeUsers();
    private final FakeIdentities identities = new FakeIdentities();
    private final List<OrgSyncRun> runs = new ArrayList<>();
    private final Map<String, String> settings = new HashMap<>();
    private final Map<String, String> integrationValues = new HashMap<>();
    private DirectorySnapshot snapshot;
    private RuntimeException failure;
    private OrgSyncService sync;

    private final DirectoryClient client = new DirectoryClient() {
        @Override public String provider() { return IntegrationService.FEISHU; }
        @Override public DirectorySnapshot fetch(IntegrationService integrations) {
            if (failure != null) {
                throw failure;
            }
            return snapshot;
        }
    };

    @BeforeEach
    void setUp() {
        TenantContext.set("acme");
        settings.put(OrgSuiteService.PROVIDER, "feishu");
        settings.put(OrgSuiteService.AUTO_SYNC, "true");
        OrgSuiteService suite = new OrgSuiteService(new FakeSettings(settings), null);
        OrgSyncRunStore runStore = new OrgSyncRunStore() {
            @Override public void save(OrgSyncRun run) { runs.add(run); }
            @Override public List<OrgSyncRun> recent(int limit) { return List.copyOf(runs); }
        };
        sync = new OrgSyncService(List.of(client), null, suite, store, users, runStore, new FakeSettings(settings));
        sync.setIdentities(identities);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void newPeopleGetAnAccountWithWhatTheDirectorySaw() {
        snapshot = new DirectorySnapshot(
                List.of(new DirectorySnapshot.Dept("d1", "R&D", null)),
                List.of(new DirectorySnapshot.Person("u9", "Boss", null, null, null, List.of(), null, true),
                        new DirectorySnapshot.Person("u1", "Ann", "ann@acme.com", "13800000001", "Dev",
                                List.of("d1"), "u9", true),
                        new DirectorySnapshot.Person("u2", "Old", null, null, null, List.of(), null, false)));
        OrgSyncRun first = sync.sync();
        assertThat(first.status()).isEqualTo("ok");
        assertThat(first.added()).isEqualTo(2);
        User ann = users.listUsers().stream().filter(u -> "feishu:u1".equals(u.externalId())).findFirst().orElseThrow();
        assertThat(ann.username()).isEqualTo("feishu_u1");
        assertThat(ann.displayName()).isEqualTo("Ann");
        assertThat(ann.phone()).isEqualTo("+8613800000001");
        assertThat(ann.enabled()).isTrue();
        assertThat(ann.source()).isEqualTo(UserSource.DIRECTORY);
        assertThat(ann.roles()).containsExactly("USER");
        assertThat(ann.managerUserId()).isEqualTo(users.listUsers().stream()
                .filter(u -> "feishu:u9".equals(u.externalId())).findFirst().orElseThrow().id());
        assertThat(store.members).singleElement().satisfies(m -> {
            assertThat(m.userId()).isEqualTo(ann.id());
            assertThat(m.departmentId()).isEqualTo(store.rows.values().iterator().next().id());
            assertThat(m.primary()).isTrue();
            assertThat(m.title()).isEqualTo("Dev");
        });
        assertThat(identities.rows).anySatisfy(i -> {
            assertThat(i.provider()).isEqualTo("feishu");
            assertThat(i.externalId()).isEqualTo("u1");
            assertThat(i.userId()).isEqualTo(ann.id());
        });
        assertThat(users.listUsers()).noneMatch(u -> "feishu:u2".equals(u.externalId())); // left: no account
        assertThat(settings).containsEntry("org.sync.status", "ok");

        sync.sync(); // still the same people: nothing added again
        assertThat(users.listUsers()).hasSize(2);
        assertThat(store.members).hasSize(1);
        assertThat(runs).hasSize(2);
    }

    @Test
    void disablesPeopleWhoLeftTheDirectory() {
        users.save(new User("dir-1", "feishu_u1", "Ann", Set.of("USER"), true, null, null, "feishu:u1",
                UserSource.DIRECTORY, Instant.now(), Instant.now()));
        snapshot = new DirectorySnapshot(List.of(), List.of());

        OrgSyncRun run = sync.sync();

        assertThat(run.disabled()).isEqualTo(1);
        assertThat(users.listUsers().get(0).enabled()).isFalse();
        assertThat(users.listUsers()).hasSize(1);
    }

    @Test
    void matchesByEmailWhenTheDirectoryHasNoPhoneForThem() {
        users.save(new User("local-2", "ann", "Ann", Set.of("USER"), true, null, null, null, UserSource.LOCAL,
                Instant.now(), Instant.now(), false, null, null, "ann@acme.com"));
        snapshot = new DirectorySnapshot(
                List.of(new DirectorySnapshot.Dept("d1", "R&D", null)),
                List.of(new DirectorySnapshot.Person("u1", "Ann", "Ann@Acme.com", null, null, List.of("d1"), null,
                        true)));

        sync.sync();

        assertThat(users.listUsers()).hasSize(1); // matched an account by its email
        assertThat(store.members).anyMatch(m -> m.userId().equals("local-2"));
    }

    @Test
    void matchesByPhoneAndOverwritesHandKeptPlacement() {
        users.save(new User("local-1", "ann", "Ann", Set.of("USER"), true, null, "+8613800000001",
                null, UserSource.LOCAL, Instant.now(), Instant.now(), false, "old-boss", null, null));
        users.save(new User("old-boss", "oldboss", "Old Boss", Set.of("USER"), true, null, null, null,
                UserSource.LOCAL, Instant.now(), Instant.now()));
        users.save(new User("boss", "boss", "Boss", Set.of("USER"), true, null, null, null, UserSource.LOCAL,
                Instant.now(), Instant.now()));
        identities.save(new UserIdentity("boss", "feishu", "u9", "Boss", Instant.now(), Instant.now()));
        store.rows.put("hand", Department.manual("hand", "Hand made", null, 0, null, Instant.now()));
        store.members.add(new DepartmentMember("local-1", "hand", true, "Old title"));
        snapshot = new DirectorySnapshot(
                List.of(new DirectorySnapshot.Dept("d1", "R&D", null)),
                List.of(new DirectorySnapshot.Person("u9", "Boss", null, null, null, List.of(), null, true),
                        new DirectorySnapshot.Person("u1", "Ann", null, "13800000001", "Lead", List.of("d1"), "u9", true)));

        sync.sync();

        assertThat(users.listUsers()).hasSize(3);
        assertThat(users.findById("local-1").orElseThrow().managerUserId()).isEqualTo("boss");
        assertThat(store.members).filteredOn(m -> m.userId().equals("local-1")).singleElement().satisfies(m -> {
            assertThat(m.departmentId()).isEqualTo(store.rows.values().stream()
                    .filter(d -> "feishu".equals(d.provider())).findFirst().orElseThrow().id());
            assertThat(m.primary()).isTrue();
            assertThat(m.title()).isEqualTo("Lead");
        });
        assertThat(store.members).noneMatch(m -> m.departmentId().equals("hand"));
        // An existing account matched by phone keeps matching by phone; it is not silently bound without approval.
        assertThat(identities.rows).noneMatch(i -> i.userId().equals("local-1"));
    }

    @Test
    void onlyStrongIdentifiersMatchExistingAccounts() {
        identities.save(new UserIdentity("boss", "feishu", "u2", "Boss", Instant.now(), Instant.now()));
        users.save(new User("local-1", "ann", "Ann", Set.of("USER"), true, null, "13800000009", null,
                UserSource.LOCAL, Instant.now(), Instant.now()));
        users.save(new User("boss", "boss", "Boss", Set.of("USER"), true, null, null, null,
                UserSource.LOCAL, Instant.now(), Instant.now()));
        snapshot = new DirectorySnapshot(
                List.of(new DirectorySnapshot.Dept("d1", "R&D", null)),
                List.of(new DirectorySnapshot.Person("u1", "Ann", null, "13800000001", null, List.of("d1"), null, true),
                        new DirectorySnapshot.Person("u2", "Boss", null, null, null, List.of("d1"), null, true),
                        new DirectorySnapshot.Person("u3", "Carl", null, "13800000003", null, List.of("d1"), null, true)));

        sync.sync();

        // A same name is not proof of identity: Ann's local account is untouched and the directory person gets her own.
        assertThat(users.listUsers()).extracting(User::displayName).containsExactlyInAnyOrder("Ann", "Ann", "Boss", "Carl");
        assertThat(users.findById("local-1").orElseThrow().externalId()).isNull();
        assertThat(identities.rows).noneMatch(i -> i.userId().equals("local-1"));
        assertThat(store.members).anyMatch(m -> m.userId().equals("boss")); // matched by its bound identity
    }

    @Test
    void doesNotOverwriteAdministratorPlacement() {
        users.save(new User("admin-1", "admin", "Admin", Set.of("ADMIN"), true, null, "+8613800000001",
                null, UserSource.LOCAL, Instant.now(), Instant.now(), false, "old-boss", null, null));
        store.rows.put("hand", Department.manual("hand", "Hand made", null, 0, null, Instant.now()));
        store.members.add(new DepartmentMember("admin-1", "hand", true, "Old title"));
        snapshot = new DirectorySnapshot(
                List.of(new DirectorySnapshot.Dept("d1", "R&D", null)),
                List.of(new DirectorySnapshot.Person("u1", "Admin", null, "13800000001", "Lead", List.of("d1"), null, true)));

        sync.sync();

        User admin = users.findById("admin-1").orElseThrow();
        assertThat(admin.managerUserId()).isEqualTo("old-boss");
        assertThat(store.members).anyMatch(m -> m.departmentId().equals("hand") && "Old title".equals(m.title()));
        assertThat(store.members).noneMatch(m -> m.userId().equals("admin-1") && m.departmentId().equals("hand") == false);
    }

    @Test
    void aFailureIsLoggedAndNothingChanges() {
        failure = new IllegalStateException("contact API denied");
        OrgSyncRun run = sync.sync();
        assertThat(run.status()).isEqualTo("failed");
        assertThat(run.error()).contains("denied");
        assertThat(settings).containsEntry(OrgSuiteService.SYNC_STATUS, "failed")
                .containsEntry(OrgSuiteService.SYNC_ERROR, "contact API denied");
        assertThat(users.listUsers()).isEmpty();
        assertThat(sync.scheduled()).isTrue();
    }

    private record FakeSettings(Map<String, String> values) implements SystemSettingStore {
        @Override public Map<String, String> all() { return Map.copyOf(values); }
        @Override public void put(String key, String value) { values.put(key, value); }
    }

    private static final class FakeOrg implements OrgStore {
        final Map<String, Department> rows = new LinkedHashMap<>();
        final List<DepartmentMember> members = new ArrayList<>();
        @Override public List<Department> departments() { return List.copyOf(rows.values()); }
        @Override public Optional<Department> department(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Department saveDepartment(Department d) { rows.put(d.id(), d); return d; }
        @Override public void deleteDepartment(String id) { rows.remove(id); }
        @Override public List<DepartmentMember> memberships() { return List.copyOf(members); }
        @Override public void setMemberships(String userId, List<DepartmentMember> memberships) {
            members.removeIf(m -> m.userId().equals(userId));
            members.addAll(memberships);
        }
        @Override public boolean hasMembers(String departmentId) {
            return members.stream().anyMatch(m -> m.departmentId().equals(departmentId));
        }
    }

    private static final class FakeUsers implements UserStore {
        final Map<String, User> rows = new LinkedHashMap<>();
        @Override public List<User> listUsers() { return List.copyOf(rows.values()); }
        @Override public Optional<User> findById(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Optional<User> findByUsername(String username) {
            return rows.values().stream().filter(u -> u.username().equals(username)).findFirst();
        }
        @Override public Optional<User> findByPhone(String phone) {
            return rows.values().stream().filter(u -> phone.equals(u.phone())).findFirst();
        }
        @Override public Optional<User> findByExternalId(String externalId) {
            return rows.values().stream().filter(u -> externalId.equals(u.externalId())).findFirst();
        }
        @Override public Optional<User> findByEmail(String email) {
            return rows.values().stream().filter(u -> email.equals(u.email())).findFirst();
        }
        @Override public User save(User user) { rows.put(user.id(), user); return user; }
        @Override public void delete(String id) { rows.remove(id); }
    }

    private static final class FakeIdentities implements UserIdentityStore {
        final List<UserIdentity> rows = new ArrayList<>();
        @Override public List<UserIdentity> listByUser(String userId) {
            return rows.stream().filter(i -> i.userId().equals(userId)).toList();
        }
        @Override public Optional<UserIdentity> find(String provider, String externalId) {
            return rows.stream()
                    .filter(i -> i.provider().equals(provider) && i.externalId().equals(externalId)).findFirst();
        }
        @Override public void save(UserIdentity identity) { rows.add(identity); }
        @Override public boolean delete(String userId, String provider) {
            return rows.removeIf(i -> i.userId().equals(userId) && i.provider().equals(provider));
        }
        @Override public void deleteByUser(String userId) {
            rows.removeIf(i -> i.userId().equals(userId));
        }
    }
}
