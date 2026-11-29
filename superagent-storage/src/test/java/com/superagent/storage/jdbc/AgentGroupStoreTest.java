package com.superagent.storage.jdbc;

import com.superagent.core.agent.AgentGroup;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Sidebar groups are each person's own within a company, through H2 in MySQL mode. */
@ExtendWith(InCompany.class)
class AgentGroupStoreTest {

    @Test
    void groupsArePerPersonAndPerCompanyAndDeletingOneUngroupsItsAgents() {
        MysqlAgentGroupStore store = new MysqlAgentGroupStore(new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:groups-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")));
        store.save("ada", new AgentGroup("g1", "增长", 1, Instant.now()));
        store.save("ada", new AgentGroup("g0", "日常", 0, Instant.now()));
        store.place("ada", "a1", "g1");
        store.place("ada", "a2", "g1");

        assertThat(store.groups("ada")).extracting(AgentGroup::name).containsExactly("日常", "增长");
        assertThat(store.groups("bob")).isEmpty();
        assertThat(store.placements("bob")).isEmpty(); // the same agent sits nowhere for someone else
        TenantContext.run(InCompany.OTHER, () -> {
            assertThat(store.groups("ada")).isEmpty();
            store.place("ada", "a1", null);
        });

        store.place("ada", "a2", null);
        assertThat(store.placements("ada")).isEqualTo(Map.of("a1", "g1"));
        store.delete("ada", "g1");
        assertThat(store.placements("ada")).isEmpty();
        assertThat(store.find("ada", "g1")).isEmpty();
    }
}
