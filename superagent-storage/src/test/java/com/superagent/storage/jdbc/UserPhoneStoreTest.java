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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A phone number belongs to one user on the whole platform. */
@ExtendWith(InCompany.class)
class UserPhoneStoreTest {

    private static JdbcTemplate db() {
        return new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:phone-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
    }

    private static User user(String id, String phone) {
        Instant now = Instant.now();
        return new User(id, id, null, Set.of("USER"), true, null, phone, null, UserSource.LOCAL, now, now);
    }

    @Test
    void numberIsUniqueAcrossCompaniesAndLookupDoesNotLeak() {
        MysqlUserStore store = new MysqlUserStore(db());
        store.save(user("a", "+8613800138000"));
        store.save(user("b", null));
        store.save(user("c", "")); // no number twice: fine

        assertThatThrownBy(() -> store.save(user("d", "+8613800138000"))).isInstanceOf(DuplicateKeyException.class);
        assertThat(store.findByPhone("+8613800138000")).hasValueSatisfying(u -> assertThat(u.id()).isEqualTo("a"));

        TenantContext.run(InCompany.OTHER, () -> {
            assertThat(store.findByPhone("+8613800138000")).isEmpty();
            assertThat(store.phoneInUse("+8613800138000", null)).isTrue();
            assertThatThrownBy(() -> store.save(user("a", "+8613800138000"))).isInstanceOf(DuplicateKeyException.class);
        });
    }

    @Test
    void migrationNormalizesNumbersAndRefusesDuplicates() {
        JdbcTemplate jdbc = db();
        jdbc.execute("CREATE TABLE app_user (company_id VARCHAR(64) NOT NULL, id VARCHAR(64) NOT NULL, username VARCHAR(190) NOT NULL, "
                + "display_name VARCHAR(255), roles VARCHAR(512), enabled TINYINT(1) NOT NULL DEFAULT 1, password_hash VARCHAR(255), "
                + "phone VARCHAR(32), external_id VARCHAR(255), source VARCHAR(16) NOT NULL, created_at DATETIME(3) NOT NULL, "
                + "updated_at DATETIME(3) NOT NULL, must_change_password TINYINT(1) NOT NULL DEFAULT 0, PRIMARY KEY (company_id, id))");
        String insert = "INSERT INTO app_user (company_id, id, username, phone, source, created_at, updated_at) VALUES (?, ?, ?, ?, 'LOCAL', NOW(), NOW())";
        jdbc.update(insert, "acme", "a", "a", "138 0013-8000");
        jdbc.update(insert, "acme", "b", "b", "");
        jdbc.update(insert, "beta", "c", "c", "+8613800138000");

        assertThatThrownBy(() -> new MysqlUserStore(jdbc)).isInstanceOf(IllegalStateException.class).hasMessageContaining("more than one user");
        assertThat(jdbc.queryForObject("SELECT phone FROM app_user WHERE id = 'a'", String.class)).isEqualTo("138 0013-8000"); // untouched

        jdbc.update("UPDATE app_user SET phone = '13900139000' WHERE id = 'c'");
        MysqlUserStore store = new MysqlUserStore(jdbc);
        assertThat(store.findByPhone("+8613800138000")).isPresent();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE phone IS NULL", Integer.class)).isEqualTo(1);
    }
}
