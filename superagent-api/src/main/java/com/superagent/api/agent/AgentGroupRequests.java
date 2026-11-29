package com.superagent.api.agent;

import java.util.List;

public final class AgentGroupRequests {

    private AgentGroupRequests() {
    }

    public record Save(String name) {
    }

    /** The caller's groups in their new order. */
    public record Order(List<String> groupIds) {
    }

    /** {@code groupId} null: take the agent out of its group. */
    public record Place(String groupId) {
    }
}
