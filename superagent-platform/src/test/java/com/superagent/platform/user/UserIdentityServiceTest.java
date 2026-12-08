package com.superagent.platform.user;

import com.superagent.api.user.SaveUserIdentityRequest;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.IdentityAlreadyBoundException;
import com.superagent.core.user.IdentityNotLinkedException;
import com.superagent.core.user.User;
import com.superagent.core.user.UserIdentity;
import com.superagent.core.user.UserIdentityStore;
import com.superagent.core.user.UserSource;
import com.superagent.core.user.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sign-in resolves an external identity to exactly one employee, or refuses; admins make and remove the links. */
class UserIdentityServiceTest {

    /** Keeps each company's rows under its own key, like the tables: a lookup never crosses companies. */
    private static final class Users implements UserStore {
        private final Map<String, Map<String, User>> companies = new ConcurrentHashMap<>();

        private Map<String, User> rows() {
            return companies.computeIfAbsent(TenantContext.require(), k -> new LinkedHashMap<>());
        }

        public List<User> listUsers() { return List.copyOf(rows().values()); }
        public Optional<User> findById(String id) { return Optional.ofNullable(rows().get(id)); }
        public Optional<User> findByUsername(String n) { return rows().values().stream().filter(u -> u.username().equals(n)).findFirst(); }
        public Optional<User> findByPhone(String p) { return rows().values().stream().filter(u -> p.equals(u.phone())).findFirst(); }
        public Optional<User> findByExternalId(String id) { return Optional.empty(); }
        public User save(User u) { rows().put(u.id(), u); return u; }
        public void delete(String id) { rows().remove(id); }
    }

    private static final class Identities implements UserIdentityStore {
        private final Map<String, List<UserIdentity>> companies = new ConcurrentHashMap<>();

        private List<UserIdentity> rows() {
            return companies.computeIfAbsent(TenantContext.require(), k -> new ArrayList<>());
        }

        public List<UserIdentity> listByUser(String userId) {
            return rows().stream().filter(i -> i.userId().equals(userId)).toList();
        }

        public Optional<UserIdentity> find(String provider, String externalId) {
            return rows().stream().filter(i -> i.provider().equals(provider) && i.externalId().equals(externalId)).findFirst();
        }

        public void save(UserIdentity identity) { rows().add(identity); }

        public boolean delete(String userId, String provider) {
            return rows().removeIf(i -> i.userId().equals(userId) && i.provider().equals(provider));
        }

        public void deleteByUser(String userId) { rows().removeIf(i -> i.userId().equals(userId)); }
    }

    private final Users users = new Users();
    private final Identities identities = new Identities();
    private final UserIdentityService service = new UserIdentityService(identities, users);

    @BeforeEach
    void rows() {
        TenantContext.set("acme");
        addUser("u1", "ada");
        addUser("u2", "bob");
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private void addUser(String id, String username) {
        Instant now = Instant.now();
        users.save(new User(id, username, username, Set.of("USER"), true, null, null, null, UserSource.LOCAL, now, now));
    }

    private static SaveUserIdentityRequest link(String provider, String externalId, String displayName) {
        return new SaveUserIdentityRequest(provider, externalId, displayName);
    }

    @Test
    void bindsFindsAndUnbindsTheEmployee() {
        service.bind("u1", link("WeCom", "wx-1", "Ada"));
        assertThat(service.findUser("wecom", "wx-1")).hasValueSatisfying(u -> assertThat(u.id()).isEqualTo("u1"));
        assertThat(service.list("u1")).singleElement().satisfies(i -> {
            assertThat(i.provider()).isEqualTo("wecom");
            assertThat(i.displayName()).isEqualTo("Ada");
        });

        service.unbind("u1", "wecom");
        assertThat(service.findUser("wecom", "wx-1")).isEmpty();
        assertThatThrownBy(() -> service.requireUser("wecom", "wx-1"))
                .isInstanceOf(IdentityNotLinkedException.class)
                .hasMessageContaining("企业微信")
                .hasMessageContaining("请联系管理员");
        assertThat(users.listUsers()).hasSize(2); // refusing never provisions an account
    }

    @Test
    void identitiesStayInTheirCompany() {
        service.bind("u1", link("wecom", "wx-1", null));

        TenantContext.run("beta", () -> {
            assertThat(service.findUser("wecom", "wx-1")).isEmpty();
            assertThatThrownBy(() -> service.requireUser("wecom", "wx-1"))
                    .isInstanceOf(IdentityNotLinkedException.class);
        });
    }

    @Test
    void refusesDuplicateBindings() {
        service.bind("u1", link("wecom", "wx-1", null));

        assertThatThrownBy(() -> service.bind("u2", link("wecom", "wx-1", null)))
                .isInstanceOf(IdentityAlreadyBoundException.class);
        assertThatThrownBy(() -> service.bind("u1", link("wecom", "wx-2", null)))
                .isInstanceOf(IdentityAlreadyBoundException.class);

        TenantContext.run("beta", () -> {
            addUser("u9", "zoe");
            service.bind("u9", link("wecom", "wx-1", null)); // another company may bind the same external id
            assertThat(service.findUser("wecom", "wx-1")).hasValueSatisfying(u -> assertThat(u.id()).isEqualTo("u9"));
        });
    }
}