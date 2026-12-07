package com.superagent.core.chat;

import java.util.Optional;

/**
 * A CLI's own session id for one of our sessions (a conversation's or a task's), as the CLI reported it in its output:
 * what the next turn resumes (v0.4 §6, run.start carries it). Kept here, not in the workspace, which may be gone.
 */
public interface CliSessionStore {

    Optional<String> find(String sessionId, String cli);

    void save(String sessionId, String cli, String cliSessionId);
}
