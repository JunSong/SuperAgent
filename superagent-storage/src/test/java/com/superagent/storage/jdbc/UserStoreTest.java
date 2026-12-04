package com.superagent.storage.jdbc;

import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(InCompany.class)
class UserStoreTest {

    private static User user(String id, String username, String phone) {
        Instant now = Instant.now();
        return new User(id, username, username, Set.of("USER"), true, null, phone, null, UserSource.LOCAL, now, now);
    }

    @Test
    void usersStayInTheirCompanyAndUsernamesAreGloballyUnique() {
        MysqlUserStore store = new MysqlUserStore(new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:user-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")));
        store.save(user("u1", "ada", "+8613800001001"));
        store.save(new User("u1", "ada", "Ada L.", Set.of("USER"), true, null, "+8613800001001", null, UserSource.LOCAL, Instant.now(), Instant.now())); // update in place
        assertThat(store.findById("u1")).hasValueSatisfying(u -> assertThat(u.displayName()).isEqualTo("Ada L."));

        TenantContext.run(InCompany.OTHER, () -> {
            assertThat(store.listUsers()).isEmpty();
            assertThat(store.findByUsername("ada")).isEmpty();
            assertThat(store.findByPhone("+8613800001")).isEmpty();
            store.delete("u1");
            store.save(user("u1", "bob", "+8613800001002")); // same id, other company: a separate row
            store.save(user("u3", "ada", "+8613800001003")); // usernames are only unique within a company
            assertThatThrownBy(() -> store.save(user("u2", "ada", "+8613800001004"))).isInstanceOf(DuplicateKeyException.class);
        });
        assertThat(store.listUsers()).singleElement().satisfies(u -> {
            assertThat(u.username()).isEqualTo("ada");
            assertThat(u.displayName()).isEqualTo("Ada L.");
        });
        assertThat(store.findByUsername("ada")).hasValueSatisfying(u -> assertThat(u.id()).isEqualTo("u1"));
    }
}
