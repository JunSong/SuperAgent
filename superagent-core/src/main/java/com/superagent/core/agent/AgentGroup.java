package com.superagent.core.agent;

import java.time.Instant;

/** One of a person's sidebar groups. */
public record AgentGroup(String id, String name, int position, Instant createdAt) {
}
