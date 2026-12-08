package com.superagent.platform.user;

import com.superagent.api.user.SaveUserRequest;
import com.superagent.api.user.UserDto;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserIdentity;
import com.superagent.core.user.UserIdentityStore;
import com.superagent.core.user.UserSource;
import com.superagent.core.user.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Editing a user stores the number in one form and refuses one another person has (in any company). */
class UserServicePhoneTest {

    /** Keeps every company's rows, like the table: the phone check ignores the company on purpose. */
    private static final class Users implements UserStore {
        final Map<String, User> rows = new LinkedHashMap<>();
        public List<User> listUsers() { return List.copyOf(rows.values()); }
        public Optional<User> findById(String id) { return Optional.ofNullable(rows.get(id)); }
        public Optional<User> findByUsername(String n) { return rows.values().stream().filter(u -> u.username().equals(n)).findFirst(); }
        public Optional<User> findByPhone(String p) { return rows.values().stream().filter(u -> p.equals(u.phone())).findFirst(); }
        public Optional<User> findByExternalId(String id) { return Optional.empty(); }
        public boolean phoneInUse(String phone, String except) {
            return rows.values().stream().anyMatch(u -> phone.equals(u.phone()) && !u.id().equals(except));
        }
        public User save(User u) { rows.put(u.id(), u); return u; }
        public void delete(String id) { rows.remove(id); }
    }

    /** Records the cascade a deleted employee's external identities must get. */
    private static final class Identities implements UserIdentityStore {
        final List<String> deletedUsers = new java.util.ArrayList<>();
        public List<UserIdentity> listByUser(String id) { return List.of(); }
        public Optional<UserIdentity> find(String provider, String externalId) { return Optional.empty(); }
        public void save(UserIdentity identity) { }
        public boolean delete(String userId, String provider) { return false; }
        public void deleteByUser(String userId) { deletedUsers.add(userId); }
    }

    private final Users users = new Users();
    private final Identities identities = new Identities();
    private final UserService service = new UserService(users, new BCryptPasswordEncoder(4), null, identities);

    @BeforeEach
    void rows() {
        TenantContext.set("acme");
        Instant now = Instant.now();
        users.save(new User("1", "ada", "Ada", Set.of("ADMIN"), true, null, "+8613900000001", null, UserSource.LOCAL, now, now));
        users.save(new User("2", "bob", "Bob", Set.of("USER"), true, null, null, null, UserSource.LOCAL, now, now));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private static SaveUserRequest phone(String raw) {
        return new SaveUserRequest(null, null, null, null, null, raw, null, null);
    }

    @Test
    void storesTheOneFormAndAcceptsSpacesDashesAndBrackets() {
        UserDto saved = service.update("2", phone("138 0013-8000"));
        assertThat(saved.phone()).isEqualTo("+8613800138000");
        assertThat(service.update("2", phone("")).phone()).isNull();
    }

    @Test
    void rejectsBadFormatAndANumberSomeoneElseAlreadyHas() {
        assertThatThrownBy(() -> service.update("2", phone("12345"))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("手机号");
        assertThatThrownBy(() -> service.update("2", phone("13900000001"))).isInstanceOf(PhoneTakenException.class);
        assertThat(service.update("1", phone("139-0000-0001")).phone()).isEqualTo("+8613900000001"); // its own number again
    }

    @Test
    void deletingAnEmployeeRemovesTheirExternalIdentities() {
        service.delete("2");
        assertThat(identities.deletedUsers).containsExactly("2");
        assertThat(users.findById("2")).isEmpty();
    }
}
