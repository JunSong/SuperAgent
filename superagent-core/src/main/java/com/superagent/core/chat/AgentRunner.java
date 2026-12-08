package com.superagent.core.chat;

/**
 * Drives one kind of CLI agent (Claude, Codex, Kimi, ...). Implementations live
 * in {@code superagent-worker}; each knows how to invoke its agent, stream the
 * output, and normalise it into {@link AgentEvent}s.
 *
 * <p>SuperAgent is agent-agnostic: adding a new agent means adding a new
 * {@code AgentRunner}, with nothing else changing.
 */
public interface AgentRunner {

    /** The agent type this runner handles. */
    AgentType type();

    /** Whether {@code cli} (a catalog key) has a runner here that can run on the account its CLI is signed in to. */
    static boolean onOwnSignIn(java.util.Map<AgentType, ? extends AgentRunner> runners, String cli) {
        for (java.util.Map.Entry<AgentType, ? extends AgentRunner> e : runners.entrySet()) {
            if (e.getKey().cliName().equals(cli)) {
                return e.getValue().runsOnOwnSignIn();
            }
        }
        return false;
    }

    /**
     * Whether it can run on an employee's own computer on the account its CLI is signed in to there (v0.4 §7): no key
     * from the company, and the platform's tools handed to the CLI with each run, not written into its own config.
     */
    default boolean runsOnOwnSignIn() {
        return false;
    }

    /**
     * Runs one turn, blocking until the agent finishes, and emits events to
     * {@code sink} as they arrive. The agent's session id, once known, is
     * emitted as a {@link AgentEventType#SYSTEM} event so the caller can persist
     * it for resuming later.
     *
     * @param request      the turn to run
     * @param sink         receives streamed events
     * @param cancellation handle the runner registers an abort action on, so the
     *                     turn can be stopped early (e.g. user hit stop)
     */
    void run(AgentRunRequest request, AgentEventSink sink, Cancellation cancellation);

    /**
     * Runs a conversation turn. A runner that can keeps the CLI running between a session's turns, so the next one
     * skips starting it; the rest run it like any other turn.
     */
    default void runChat(AgentRunRequest request, AgentEventSink sink, Cancellation cancellation) {
        run(request, sink, cancellation);
    }
}
