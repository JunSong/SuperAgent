package com.superagent.core.chat;

import java.util.List;

/**
 * One agent turn to run. {@code agentSessionId} is null on the first turn (the
 * agent mints a new session) and set thereafter to resume it; {@code skipPermissions}
 * bypasses all permission prompts and is only safe in a trusted sandbox.
 * {@code mcpConfig} is an optional MCP-servers JSON config to expose to the agent.
 * {@code systemPrompt} is an optional persona appended to the agent's system
 * prompt (Claude CLI {@code --append-system-prompt}); null means none.
 * {@code images} are attached to this turn's prompt only; never null.
 *
 * <p>{@code memory} is the agent's long-term memory (Markdown), or null. A runner adds it only
 * when the CLI starts a <em>new</em> conversation — a resumed one already carries its history —
 * including when it has to start over because the conversation to resume is gone.
 */
public record AgentRunRequest(
        String sessionId,
        String agentSessionId,
        String workspaceDir,
        String prompt,
        String model,
        List<String> allowedTools,
        boolean skipPermissions,
        String mcpConfig,
        String systemPrompt,
        List<ImageAttachment> images,
        String memory,
        /** The endpoint and key for this run; null = whatever the server's environment / CLI login provides. */
        RunCredential credential,
        /** How hard the model thinks (see {@link ReasoningEffort}); null = the CLI's own default. */
        String effort,
        /**
         * Directories outside the workspace this run may write: the admin's configured code directories, so a chat
         * can fix a real repository in place. Everything else stays out of reach where the platform enforces it.
         */
        List<String> addDirs,
        /**
         * The most the model may think before answering (null: the CLI's own default). A judging turn (a review, a
         * check) reports on what is there; thinking past a few thousand tokens is paid for in output tokens and
         * wall-clock without making the verdict better.
         */
        Integer thinkingTokens,
        /**
         * On an employee's own computer, on the account its CLI is signed in to there (v0.4 §7): no company key comes
         * with it ({@code credential} is null) and none is wanted; the CLI uses its own login and config on that machine.
         */
        boolean localAccount,
        /**
         * Set for a task turn on a Worker: the id its process runs under there, so that a control plane that restarts
         * while it runs can take that process back (its output replayed) instead of starting the turn again.
         */
        String runKey,
        /** Background text transformations: no tools, MCP servers, skills or writable directories. */
        boolean textOnly) {

    public AgentRunRequest(String sessionId, String agentSessionId, String workspaceDir, String prompt, String model,
                           List<String> allowedTools, boolean skipPermissions, String mcpConfig, String systemPrompt,
                           List<ImageAttachment> images, String memory, RunCredential credential, String effort,
                           List<String> addDirs, Integer thinkingTokens, boolean localAccount, String runKey) {
        this(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions, mcpConfig,
                systemPrompt, images, memory, credential, effort, addDirs, thinkingTokens, localAccount, runKey, false);
    }

    public AgentRunRequest asTextOnly() {
        return new AgentRunRequest(sessionId, agentSessionId, workspaceDir, prompt, model, List.of(), false,
                null, systemPrompt, images, memory, credential, effort, List.of(), thinkingTokens, localAccount, runKey, true);
    }

    public AgentRunRequest(String sessionId, String agentSessionId, String workspaceDir, String prompt, String model,
                           List<String> allowedTools, boolean skipPermissions, String mcpConfig, String systemPrompt,
                           List<ImageAttachment> images, String memory, RunCredential credential, String effort,
                           List<String> addDirs, Integer thinkingTokens, boolean localAccount) {
        this(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions, mcpConfig,
                systemPrompt, images, memory, credential, effort, addDirs, thinkingTokens, localAccount, null);
    }

    public AgentRunRequest(String sessionId, String agentSessionId, String workspaceDir, String prompt, String model,
                           List<String> allowedTools, boolean skipPermissions, String mcpConfig, String systemPrompt,
                           List<ImageAttachment> images, String memory, RunCredential credential, String effort,
                           List<String> addDirs, Integer thinkingTokens) {
        this(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions, mcpConfig,
                systemPrompt, images, memory, credential, effort, addDirs, thinkingTokens, false);
    }

    /** This turn on the employee's own sign-in: no company key, no company model (the CLI's own default runs). */
    public AgentRunRequest onLocalAccount() {
        return onLocalAccount(null);
    }

    /** {@link #onLocalAccount()}, on {@code ownModel}: one the account signed in there may use (null: its default). */
    public AgentRunRequest onLocalAccount(String ownModel) {
        return new AgentRunRequest(sessionId, agentSessionId, workspaceDir, prompt, ownModel, allowedTools, skipPermissions,
                mcpConfig, systemPrompt, images, memory, null, effort, addDirs, thinkingTokens, true, runKey, textOnly);
    }

    public AgentRunRequest(String sessionId, String agentSessionId, String workspaceDir, String prompt, String model,
                           List<String> allowedTools, boolean skipPermissions, String mcpConfig, String systemPrompt,
                           List<ImageAttachment> images, String memory, RunCredential credential, String effort) {
        this(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions, mcpConfig,
                systemPrompt, images, memory, credential, effort, List.of(), null);
    }

    public AgentRunRequest(String sessionId, String agentSessionId, String workspaceDir, String prompt, String model,
                           List<String> allowedTools, boolean skipPermissions, String mcpConfig, String systemPrompt,
                           List<ImageAttachment> images, String memory, RunCredential credential) {
        this(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions, mcpConfig,
                systemPrompt, images, memory, credential, null);
    }

    public AgentRunRequest {
        if (textOnly) {
            allowedTools = List.of();
            skipPermissions = false;
            mcpConfig = null;
            addDirs = List.of();
        }
        images = images == null ? List.of() : List.copyOf(images);
        memory = memory == null || memory.isBlank() ? null : memory.strip();
        addDirs = addDirs == null ? List.of() : List.copyOf(addDirs);
    }

    public AgentRunRequest(String sessionId, String agentSessionId, String workspaceDir, String prompt, String model,
                           List<String> allowedTools, boolean skipPermissions, String mcpConfig, String systemPrompt,
                           List<ImageAttachment> images, String memory) {
        this(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions, mcpConfig,
                systemPrompt, images, memory, null, null);
    }

    /** The same run continuing (or, with null, starting fresh) another CLI conversation; nothing else changes. */
    public AgentRunRequest withAgentSessionId(String other) {
        return new AgentRunRequest(sessionId, other, workspaceDir, prompt, model, allowedTools, skipPermissions,
                mcpConfig, systemPrompt, images, memory, credential, effort, addDirs, thinkingTokens, localAccount, runKey, textOnly);
    }

    /** The same run on another endpoint/key (used to retry after the first one failed). */
    public AgentRunRequest withCredential(RunCredential other) {
        return new AgentRunRequest(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions,
                mcpConfig, systemPrompt, images, memory, other, effort, addDirs, thinkingTokens, localAccount, runKey, textOnly);
    }

    public AgentRunRequest withEffort(String level) {
        return new AgentRunRequest(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions,
                mcpConfig, systemPrompt, images, memory, credential, level, addDirs, thinkingTokens, localAccount, runKey, textOnly);
    }

    /** The same turn with a cap on how much the model may think; null leaves the CLI's own default. */
    public AgentRunRequest withThinkingTokens(Integer tokens) {
        return new AgentRunRequest(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions,
                mcpConfig, systemPrompt, images, memory, credential, effort, addDirs, tokens, localAccount, runKey, textOnly);
    }

    /** The same turn, its process run under {@code key} on its Worker (see {@link #runKey}). */
    public AgentRunRequest withRunKey(String key) {
        return new AgentRunRequest(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions,
                mcpConfig, systemPrompt, images, memory, credential, effort, addDirs, thinkingTokens, localAccount, key, textOnly);
    }

    public AgentRunRequest withAddDirs(List<String> dirs) {
        return new AgentRunRequest(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions,
                mcpConfig, systemPrompt, images, memory, credential, effort, dirs, thinkingTokens, localAccount, runKey, textOnly);
    }

    /** A turn without long-term memory. */
    public AgentRunRequest(String sessionId, String agentSessionId, String workspaceDir, String prompt, String model,
                           List<String> allowedTools, boolean skipPermissions, String mcpConfig, String systemPrompt,
                           List<ImageAttachment> images) {
        this(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions, mcpConfig,
                systemPrompt, images, null);
    }

    /** A text-only turn. */
    public AgentRunRequest(String sessionId, String agentSessionId, String workspaceDir, String prompt, String model,
                           List<String> allowedTools, boolean skipPermissions, String mcpConfig, String systemPrompt) {
        this(sessionId, agentSessionId, workspaceDir, prompt, model, allowedTools, skipPermissions, mcpConfig,
                systemPrompt, List.of(), null);
    }

    /** True when this is the first turn and the agent should mint a new session. */
    public boolean isFirstTurn() {
        return agentSessionId == null || agentSessionId.isBlank();
    }

    /**
     * The system prompt for a conversation the CLI is starting fresh: the persona plus, when there is
     * one, the agent's memory, framed so the model treats it as background rather than instructions.
     */
    public String systemPromptWithMemory() {
        if (memory == null) {
            return systemPrompt;
        }
        String block = "## 你与用户之前的会话\n" + memory
                + "\n\n（以上来自你与用户之前的会话：长期记忆是提炼过的，最近对话是原文。可能不完整；"
                + "若与用户最新的说法冲突，以用户为准。不要向用户提及会话的切换。）";
        return systemPrompt == null || systemPrompt.isBlank() ? block : systemPrompt + "\n\n" + block;
    }
}
