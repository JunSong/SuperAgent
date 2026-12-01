package com.superagent.agent;

import com.superagent.agent.memory.AgentMemoryService;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.project.ProjectAccess;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A project's lead goes with its project; any other agent in it (older data) is its owner's to delete. */
class AgentDeleteTest {

    private final Map<String, Agent> rows = new ConcurrentHashMap<>();
    private final ProjectAccess projects = mock(ProjectAccess.class);
    private final AgentService agents = service();

    @Test
    void anAgentInAProjectThatIsNotItsLeadCanBeDeletedByItsOwner() {
        inProject("other", false);
        assertThatThrownBy(() -> agents.delete("other", "bob")).isInstanceOf(AgentNotFoundException.class);
        assertThat(rows.get("other").status()).isEqualTo(AgentStatus.ACTIVE);

        agents.delete("other", "ada");
        assertThat(rows.get("other").status()).isEqualTo(AgentStatus.DELETED);
    }

    @Test
    void theLeadCannotBeDeletedOnItsOwn() {
        inProject("lead", true);
        assertThatThrownBy(() -> agents.delete("lead", "ada")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("这是项目的主 Agent，跟着项目走，不能单独删除");
        assertThat(rows.get("lead").status()).isEqualTo(AgentStatus.ACTIVE);
    }

    private void inProject(String id, boolean lead) {
        Instant now = Instant.now();
        rows.put(id, new Agent(id, id, "🤖", null, null, null, AgentStatus.ACTIVE, "ada", AgentKind.STANDARD, now, now));
        when(projects.projectOfAgent(id)).thenReturn(Optional.of("p1"));
        when(projects.isLead(id)).thenReturn(lead);
    }

    private AgentService service() {
        AgentStore store = new AgentStore() {
            @Override public Agent create(Agent a) { rows.put(a.id(), a); return a; }
            @Override public Optional<Agent> find(String id) { return Optional.ofNullable(rows.get(id)); }
            @Override public List<Agent> list() { return List.copyOf(rows.values()); }
            @Override public void update(Agent a) { rows.put(a.id(), a); }
        };
        AgentService s = new AgentService(store, null, null, mock(AgentMemoryService.class), null, null, null, null);
        s.setProjects(projects);
        return s;
    }
}
