package com.superagent.core.chat;

import java.util.List;
import java.util.Optional;

/**
 * Persistence SPI for chat state, implemented on MySQL in {@code superagent-storage}.
 * All methods are expected to be thread-safe.
 *
 * <p>The model is append-heavy: messages and events are only ever added, while
 * a session's metadata ({@code agentSessionId}, {@code title}, {@code status})
 * is updated in place via {@link #updateSession(ChatSession)}.
 */
public interface ChatStore {

    // --- sessions ---

    ChatSession createSession(ChatSession session);

    Optional<ChatSession> findSession(String sessionId);

    List<ChatSession> listSessions();

    /** Sessions owned by {@code agentId}, newest first; empty for an unknown agent. */
    List<ChatSession> listSessionsByAgent(String agentId);

    /** Replaces the stored session metadata for {@code session.id()}. */
    void updateSession(ChatSession session);

    // --- messages ---

    ChatMessage appendMessage(ChatMessage message);

    List<ChatMessage> listMessages(String sessionId);

    /** Updates the stored content of one message in place. */
    void updateMessage(String sessionId, String messageId, String content);

    // --- events ---

    void appendEvent(AgentEvent event);

    List<AgentEvent> listEvents(String sessionId);

    /** Events after a mark, oldest first, at most {@code limit}: what polling a running task needs. */
    default List<AgentEvent> listEventsAfter(String sessionId, java.time.Instant afterAt, long afterSeq, int limit) {
        return listEvents(sessionId).stream()
                .filter(e -> afterAt == null ? e.seq() > afterSeq
                        : e.createdAt().isAfter(afterAt) || (e.createdAt().equals(afterAt) && e.seq() > afterSeq))
                .limit(limit).toList();
    }

    /**
     * The next unused sequence number. Platform notes (a step starting, a verification passing) are appended
     * outside the agent's own stream, which numbers its events; without a real number they would sort past the
     * end and polling could never advance beyond them.
     */
    default long nextSeq(String sessionId) {
        return listEvents(sessionId).stream().filter(e -> e.seq() > 0 && e.seq() < Long.MAX_VALUE)
                .mapToLong(AgentEvent::seq).max().orElse(0) + 1;
    }

    /** The last {@code limit} events before {@code beforeSeq} ({@link Long#MAX_VALUE} for the newest), oldest first. */
    default List<AgentEvent> listEventsBefore(String sessionId, long beforeSeq, int limit) {
        List<AgentEvent> all = listEventsBeforeUnbounded(sessionId, beforeSeq);
        return all.size() <= limit ? all : all.subList(all.size() - limit, all.size());
    }

    /** Whether more events exist before {@code beforeSeq}: the page offers "load earlier" only then. */
    default List<AgentEvent> listEventsBeforeUnbounded(String sessionId, long beforeSeq) {
        return listEvents(sessionId).stream().filter(e -> e.seq() < beforeSeq).toList();
    }

    default long countEvents(String sessionId) {
        return listEvents(sessionId).size();
    }

    /** Role and time of every message, without its text (a task's timing reads only these). */
    default List<MessageTime> messageTimes(String sessionId) {
        return listMessages(sessionId).stream().map(m -> new MessageTime(m.role(), m.createdAt())).toList();
    }

    /** The session's events of one type, oldest first (e.g. its compactions, without every streamed delta). */
    default List<AgentEvent> listEvents(String sessionId, AgentEventType type) {
        return listEvents(sessionId).stream().filter(e -> e.type() == type).toList();
    }
}
