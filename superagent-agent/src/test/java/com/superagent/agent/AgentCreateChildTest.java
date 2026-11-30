package com.superagent.agent;

import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentGroup;
import com.superagent.core.agent.AgentGroupStore;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.project.ProjectAccess;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Agents making agents in a chat: the new one is the speaker's and sits in the speaker's group of the agent that made
 * it. Groups are each person's own: one person's grouping never moves anything for another.
 */
class AgentCreateChildTest {

    private final Map<String, Agent> rows = new LinkedHashMap<>();
    private final ProjectAccess projects = mock(ProjectAccess.class);
    private final AgentGroupStore groupStore = new MemoryGroups();
    private final AgentService agents = service();
    private final AgentGroupService groups = new AgentGroupService(groupStore, agents);

    @Test
    void theNewAgentJoinsItsMakersGroupAndGroupsArePerPerson() {
        rows.put("writer", agent("writer", "写作助手", "alice"));
        when(projects.projectOfAgent(org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.empty());
        String work = groups.create("alice", "写作").id();
        groups.place("alice", "writer", work);

        Agent made = agents.createChild("alice", "writer", "周报助手", "每周五整理周报", null, null, List.of());
        assertThat(made.owner()).isEqualTo("alice");
        assertThat(groupStore.placements("alice")).containsEntry(made.id(), work);

        // A collaborator on alice's agent gets an agent of their own; bob hasn't grouped "writer", so neither is it.
        Agent bobs = agents.createChild("bob", "writer", "校对助手", "校对错别字", null, null, List.of());
        assertThat(bobs.owner()).isEqualTo("bob");
        assertThat(groupStore.placements("bob")).isEmpty();
        assertThatThrownBy(() -> groups.place("bob", made.id(), work)).isInstanceOf(RuntimeException.class); // not his

        assertThatThrownBy(() -> groups.create("alice", " 写作 ")).hasMessageContaining("已经有");
        groups.delete("alice", work);
        assertThat(groupStore.placements("alice")).isEmpty(); // its agents become ungrouped, nothing else changes
        assertThat(rows).containsKey(made.id());

        assertThatThrownBy(() -> agents.createChild("alice", "writer", "周报助手", "again", null, null, List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("已经有一个叫「周报助手」");
    }

    @Test
    void onePersonCanOnlyHaveSoManyAgents() {
        for (int i = 0; i < AgentService.MAX_AGENTS_PER_USER; i++) {
            rows.put("a" + i, agent("a" + i, "Agent " + i, "alice"));
        }
        assertThatThrownBy(() -> agents.createChild("alice", "a0", "再来一个", "x", null, null, List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("到上限");
    }

    private AgentService service() {
        AgentStore store = new AgentStore() {
            @Override public Agent create(Agent a) { rows.put(a.id(), a); return a; }
            @Override public Optional<Agent> find(String id) { return Optional.ofNullable(rows.get(id)); }
            @Override public List<Agent> list() { return List.copyOf(rows.values()); }
            @Override public void update(Agent a) { rows.put(a.id(), a); }
        };
        com.superagent.agent.chat.ChatService chats = mock(com.superagent.agent.chat.ChatService.class);
        when(chats.createSession(org.mockito.ArgumentMatchers.any())).thenReturn(mock(com.superagent.api.chat.SessionDto.class));
        AgentService s = new AgentService(store, chats, null, null, null, null, null, null);
        s.setGroups(groupStore);
        s.setProjects(projects);
        return s;
    }

    private static final class MemoryGroups implements AgentGroupStore {
        private final Map<String, Map<String, AgentGroup>> groups = new LinkedHashMap<>();
        private final Map<String, Map<String, String>> placed = new LinkedHashMap<>();

        @Override public List<AgentGroup> groups(String u) { return List.copyOf(groups.getOrDefault(u, Map.of()).values()); }
        @Override public Optional<AgentGroup> find(String u, String id) { return Optional.ofNullable(groups.getOrDefault(u, Map.of()).get(id)); }
        @Override public void save(String u, AgentGroup g) { groups.computeIfAbsent(u, k -> new LinkedHashMap<>()).put(g.id(), g); }
        @Override public void delete(String u, String id) {
            groups.getOrDefault(u, new LinkedHashMap<>()).remove(id);
            placed.getOrDefault(u, new LinkedHashMap<>()).values().removeIf(id::equals);
        }
        @Override public Map<String, String> placements(String u) { return Map.copyOf(placed.getOrDefault(u, Map.of())); }
        @Override public void place(String u, String agentId, String groupId) {
            Map<String, String> m = placed.computeIfAbsent(u, k -> new LinkedHashMap<>());
            if (groupId == null) m.remove(agentId); else m.put(agentId, groupId);
        }
    }

    private static Agent agent(String id, String name, String owner) {
        Instant now = Instant.now();
        return new Agent(id, name, "🤖", null, null, null, AgentStatus.ACTIVE, owner, AgentKind.STANDARD, now, now);
    }
}
