package com.superagent.agent.chat;

import com.superagent.agent.log.AgentLogService;
import com.superagent.agent.memory.AgentMemoryService;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.ChatSession;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.chat.SessionStatus;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.settings.SettingsService;
import com.superagent.runtime.cli.Compaction;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A conversation keeps going however long it gets: the model's CLI compacts it. It moves to a new session only on a
 * model switch, repeated failures, or a context the CLI couldn't compact.
 */
class LongSessionTest {

    private final List<ChatSession> sessions = new ArrayList<>();
    private final List<ChatMessage> messages = new ArrayList<>();
    private final ChatStore store = mock(ChatStore.class);
    private final AgentLogService runLog = mock(AgentLogService.class);

    private final AgentMemoryService memory = new AgentMemoryService(null, store, null, null, null, List.of(),
            10, 2, 30, 3, "Asia/Shanghai", 10, 60000, runLog) {
        @Override public String lastModel(String agentId) { return "opus"; }
        @Override public boolean modelChanged(String agentId, String model) { return false; }
        @Override public void recordModel(Agent agent, String model) { }
        @Override public void consolidateSoon(Agent agent) { }
    };

    private final Agent agent = new Agent("a1", "Ada", null, null, null, null, AgentStatus.ACTIVE, "alice",
            AgentKind.STANDARD, Instant.now(), Instant.now());
    private final ChatService chat;

    LongSessionTest() {
        when(store.listSessionsByAgent("a1")).thenAnswer(i -> List.copyOf(sessions));
        when(store.listMessages(anyString())).thenAnswer(i -> messages.stream().filter(m -> m.sessionId().equals(i.getArgument(0))).toList());
        when(store.createSession(any())).thenAnswer(i -> {
            sessions.add(i.getArgument(0));
            return i.getArgument(0);
        });
        chat = new ChatService(store, null, mock(SettingsService.class), null, null, null, null, memory, runLog, List.of(),
                mock(com.superagent.runtime.mcp.McpGrants.class), null, null, "/tmp/sa-long-session", "", "Read", false, 1000, false, "");
        Instant t = Instant.now().minusSeconds(3600);
        sessions.add(new ChatSession("old", "Ada", AgentType.CLAUDE, "cli-1", "/tmp/ws", "a1", SessionStatus.ACTIVE, t, t,
                "opus", ChatSession.FIRST, 0));
    }

    @Test
    void aLongConversationStaysInItsSession() {
        for (int i = 0; i < 500; i++) {
            messages.add(new ChatMessage("m" + i, "old", MessageRole.ASSISTANT, "回复" + i, Instant.now()));
        }
        TenantContext.run("A", () -> assertThat(chat.sessionForTurn(agent, "opus").id()).isEqualTo("old"));
        assertThat(sessions).hasSize(1);
    }

    @Test
    void aCompactionIsReportedOrInferredFromTheContextShrinking() {
        assertThat(Compaction.payload("auto", 182_000, 31_000)).isEqualTo("{\"trigger\":\"auto\",\"pre\":182000,\"post\":31000}");
        assertThat(Compaction.payload(null, 0, 31_000)).isEqualTo("{\"trigger\":\"auto\",\"post\":31000}");

        assertThat(Compaction.inferred(180_000, 40_000)).isTrue();
        assertThat(Compaction.inferred(180_000, 150_000)).isFalse(); // ordinary variation between turns
        assertThat(Compaction.inferred(20_000, 2_000)).isFalse();    // too small to tell
        assertThat(Compaction.inferred(180_000, 0)).isFalse();       // nothing measured this turn
    }

    @Test
    void onlyAContextOverflowCountsAsOne() {
        assertThat(Compaction.overflow("API Error: 400 prompt is too long: 210000 tokens > 200000 maximum")).isTrue();
        assertThat(Compaction.overflow("context_length_exceeded")).isTrue();
        assertThat(Compaction.overflow("Credit balance is too low")).isFalse();
        assertThat(Compaction.overflow(null)).isFalse();
    }
}
