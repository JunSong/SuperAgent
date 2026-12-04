package com.superagent.storage.jdbc;

import com.superagent.core.requirement.RequirementSourceConfig;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** The company's requirement source configuration, through H2 in MySQL mode. */
@ExtendWith(InCompany.class)
class RequirementSourceConfigStoreTest {

    private final MysqlRequirementSourceConfigStore store = new MysqlRequirementSourceConfigStore(
            new JdbcTemplate(new DriverManagerDataSource(
                    "jdbc:h2:mem:reqsrc-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")));

    @Test
    void savesOneRowPerCompany() {
        assertThat(store.find()).isEmpty();

        store.save(RequirementSourceConfig.builtin(Instant.now()));
        assertThat(store.find()).hasValueSatisfying(c -> {
            assertThat(c.sourceKey()).isEqualTo("builtin");
            assertThat(c.state()).isEqualTo(RequirementSourceConfig.State.ACTIVE);
            assertThat(c.connectorId()).isNull();
        });

        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS); // DATETIME(3) keeps millis
        store.save(new RequirementSourceConfig("mcp", "jira-dc-1", "{\"ops\":{}}",
                RequirementSourceConfig.State.NEEDS_REVIEW, "admin", now, now));
        assertThat(store.find()).hasValueSatisfying(c -> {
            assertThat(c.sourceKey()).isEqualTo("mcp");
            assertThat(c.connectorId()).isEqualTo("jira-dc-1");
            assertThat(c.mappingJson()).isEqualTo("{\"ops\":{}}");
            assertThat(c.state()).isEqualTo(RequirementSourceConfig.State.NEEDS_REVIEW);
            assertThat(c.confirmedBy()).isEqualTo("admin");
            assertThat(c.confirmedAt()).isEqualTo(now);
        });

        TenantContext.run(InCompany.OTHER, () -> {
            assertThat(store.find()).isEmpty();
            store.save(RequirementSourceConfig.builtin(Instant.now()));
        });
        assertThat(store.find()).hasValueSatisfying(c -> assertThat(c.sourceKey()).isEqualTo("mcp"));
    }
}
