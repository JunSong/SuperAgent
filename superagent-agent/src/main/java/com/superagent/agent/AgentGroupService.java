package com.superagent.agent;

import com.superagent.api.agent.AgentGroupDto;
import com.superagent.core.agent.AgentGroup;
import com.superagent.core.agent.AgentGroupStore;
import com.superagent.core.error.NotFoundException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Each person's sidebar groups: made, renamed, ordered and removed by that person only, for the agents they can see. */
@Service
public class AgentGroupService {

    static final int MAX_GROUPS = 30;
    private static final int MAX_NAME = 32;

    private final AgentGroupStore store;
    private final AgentService agents;

    public AgentGroupService(AgentGroupStore store, AgentService agents) {
        this.store = store;
        this.agents = agents;
    }

    public List<AgentGroupDto> list(String user) {
        return store.groups(user).stream().map(g -> new AgentGroupDto(g.id(), g.name(), g.position())).toList();
    }

    public AgentGroupDto create(String user, String name) {
        List<AgentGroup> mine = store.groups(user);
        if (mine.size() >= MAX_GROUPS) {
            throw new IllegalArgumentException("分组最多 " + MAX_GROUPS + " 个");
        }
        String clean = name(name, mine, null);
        int next = mine.stream().mapToInt(AgentGroup::position).max().orElse(-1) + 1;
        AgentGroup g = new AgentGroup(UUID.randomUUID().toString(), clean, next, Instant.now());
        store.save(user, g);
        return new AgentGroupDto(g.id(), g.name(), g.position());
    }

    public AgentGroupDto rename(String user, String groupId, String name) {
        AgentGroup g = require(user, groupId);
        AgentGroup renamed = new AgentGroup(g.id(), name(name, store.groups(user), g.id()), g.position(), g.createdAt());
        store.save(user, renamed);
        return new AgentGroupDto(renamed.id(), renamed.name(), renamed.position());
    }

    /** The agents in it become ungrouped; the agents themselves are untouched. */
    public void delete(String user, String groupId) {
        require(user, groupId);
        store.delete(user, groupId);
    }

    public void reorder(String user, List<String> groupIds) {
        List<AgentGroup> mine = store.groups(user);
        for (int i = 0; i < groupIds.size(); i++) {
            String id = groupIds.get(i);
            AgentGroup g = mine.stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow(() -> new GroupNotFound(id));
            store.save(user, new AgentGroup(g.id(), g.name(), i, g.createdAt()));
        }
    }

    /** Moves an agent the user can see into one of their groups ({@code groupId} null: out of any). */
    public void place(String user, String agentId, String groupId) {
        if (agents.requireViewer(agentId, user).isSuper()) {
            throw new IllegalArgumentException("SuperAgent 固定在最上面，不放进分组");
        }
        String id = groupId == null || groupId.isBlank() ? null : require(user, groupId).id();
        store.place(user, agentId, id);
    }

    /**
     * For an agent acting on the user's word ("put it in 增长"): the group with that name, made when there is none;
     * {@code name} null or blank takes the agent out of its group. Returns the group's name (null: ungrouped).
     */
    public String placeByName(String user, String agentId, String name) {
        String clean = name == null ? "" : name.strip();
        if (clean.isEmpty()) {
            place(user, agentId, null);
            return null;
        }
        AgentGroup g = store.groups(user).stream().filter(x -> x.name().equalsIgnoreCase(clean)).findFirst().orElse(null);
        String id = g != null ? g.id() : create(user, clean).id();
        place(user, agentId, id);
        return g != null ? g.name() : clean;
    }

    /** Agent id → the name of the user's group it is in. */
    public Map<String, String> groupNames(String user) {
        Map<String, String> names = new HashMap<>();
        store.groups(user).forEach(g -> names.put(g.id(), g.name()));
        Map<String, String> out = new HashMap<>();
        store.placements(user).forEach((agent, group) -> {
            if (names.containsKey(group)) {
                out.put(agent, names.get(group));
            }
        });
        return out;
    }

    private AgentGroup require(String user, String groupId) {
        return store.find(user, groupId).orElseThrow(() -> new GroupNotFound(groupId));
    }

    private static String name(String raw, List<AgentGroup> mine, String except) {
        String clean = raw == null ? "" : raw.strip();
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("分组需要一个名字");
        }
        if (clean.length() > MAX_NAME) {
            throw new IllegalArgumentException("分组名最多 " + MAX_NAME + " 个字");
        }
        if (mine.stream().anyMatch(g -> !g.id().equals(except) && g.name().equalsIgnoreCase(clean))) {
            throw new IllegalArgumentException("已经有一个叫「" + clean + "」的分组了");
        }
        return clean;
    }

    static final class GroupNotFound extends NotFoundException {
        GroupNotFound(String id) {
            super("没有这个分组：" + id);
        }
    }
}
