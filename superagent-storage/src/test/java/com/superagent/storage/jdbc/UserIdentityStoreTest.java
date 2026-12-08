package com.superagent.storage.jdbc;

import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.IdentityAlreadyBoundException;
import com.superagent.core.user.UserIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(InCompany.class)
class UserIdentityStoreTest {

    private static MysqlUserIdentityStore store() {
        return new MysqlUserIdentityStore(new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:identity-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")));
    }

    private static UserIdentity identity(String userId, String provider, String externalId) {
        Instant now = Instant.now();
        return new UserIdentity(userId, provider, externalId, null, now, now);
    }

    @Test
    void findsTheEmployeeAndNeverAnotherCompanys() {
        MysqlUserIdentityStore store = store();
        store.save(identity("u1", "wecom", "wx-1"));

        assertThat(store.find("wecom", "wx-1")).hasValueSatisfying(i -> assertThat(i.userId()).isEqualTo("u1"));
        assertThat(store.listByUser("u1")).singleElement();

        TenantContext.run(InCompany.OTHER, () -> {
            assertThat(store.find("wecom", "wx-1")).isEmpty();
            assertThat(store.listByUser("u1")).isEmpty();
            store.save(identity("u9", "wecom", "wx-1")); // the same external id in another company is separate
            assertThat(store.find("wecom", "wx-1")).hasValueSatisfying(i -> assertThat(i.userId()).isEqualTo("u9"));
        });

        assertThat(store.find("wecom", "wx-1")).hasValueSatisfying(i -> assertThat(i.userId()).isEqualTo("u1"));
    }

    @Test
    void refusesDuplicateBindings() {
        MysqlUserIdentityStore store = store();
        store.save(identity("u1", "wecom", "wx-1"));

        assertThatThrownBy(() -> store.save(identity("u2", "wecom", "wx-1")))
                .isInstanceOf(IdentityAlreadyBoundException.class);
        assertThatThrownBy(() -> store.save(identity("u1", "wecom", "wx-2")))
                .isInstanceOf(IdentityAlreadyBoundException.class);

        store.save(identity("u1", "oidc", "sub-1")); // one identity per provider: a second provider is fine
        assertThat(store.listByUser("u1")).hasSize(2);
    }

    @Test
    void unbindingRemovesTheLookup() {
        MysqlUserIdentityStore store = store();
        store.save(identity("u1", "wecom", "wx-1"));
        store.save(identity("u2", "oidc", "sub-2"));

        assertThat(store.delete("u1", "wecom")).isTrue();
        assertThat(store.find("wecom", "wx-1")).isEmpty();
        assertThat(store.delete("u1", "wecom")).isFalse();

        store.deleteByUser("u2");
        assertThat(store.listByUser("u2")).isEmpty();
    }
}