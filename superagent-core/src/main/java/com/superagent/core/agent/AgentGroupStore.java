package com.superagent.core.agent;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Each person's own sidebar groups: a label for organising the agents they see, nothing more (no access, no context,
 * no say in who does what). Per company and user, so a shared agent sits in a different group for everyone; an agent
 * is in at most one of a person's groups.
 */
public interface AgentGroupStore {

    /** The user's groups, in their order. */
    List<AgentGroup> groups(String userId);

    Optional<AgentGroup> find(String userId, String groupId);

    /** Insert or replace by user + id. */
    void save(String userId, AgentGroup group);

    /** Removes the group; the agents in it become ungrouped. */
    void delete(String userId, String groupId);

    /** Agent id → the user's group it is in. */
    Map<String, String> placements(String userId);

    /** Puts the agent into one of the user's groups (null: ungrouped). */
    void place(String userId, String agentId, String groupId);
}
