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

    /** Its workspace on this server (from before the Workers) or on a Worker that's gone: a new one, on a Worker. */
    @Test
    void aConversationWhoseMachineCantTakeRunsMovesToANewWorkspace(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) {
        com.superagent.worker.hub.WorkspacePlacement placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        String there = tmp.resolve("on-a-worker").toString();
        when(placement.usable(anyString())).thenAnswer(i -> !"/tmp/ws".equals(i.getArgument(0)));
        when(placement.fits(anyString(), anyString(), any())).thenReturn(true);
        when(placement.place(org.mockito.ArgumentMatchers.eq("chats"), anyString(), org.mockito.ArgumentMatchers.isNull(), any(), anyString()))
                .thenReturn(there);
        chat.setPlacement(placement);

        ChatSession moved = TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus"));
        assertThat(moved.id()).isNotEqualTo("old");
        assertThat(moved.workspaceDir()).isEqualTo(there);
        assertThat(moved.reason()).isEqualTo(ChatSession.MACHINE);
        assertThat(TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus")).id()).as("and stays there")
                .isEqualTo(moved.id());
    }

    /**
     * v0.4 §7: a shared agent runs each member's turn where that member runs it: Bob's on his own computer, Alice's
     * back in the cloud workspace it had, never Alice's on Bob's computer.
     */
    @Test
    void eachSpeakersTurnRunsWhereTheyRunTheAgent() {
        com.superagent.worker.hub.WorkspacePlacement placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        com.superagent.worker.hub.RunLocations locations = mock(com.superagent.worker.hub.RunLocations.class);
        when(locations.forAgent("alice", "a1")).thenReturn("cloud");
        when(locations.forAgent("bob", "a1")).thenReturn("my_computer");
        when(placement.usable(anyString())).thenReturn(true);
        when(placement.fits(anyString(), anyString(), any())).thenAnswer(i -> i.getArgument(0).equals("bob-pc")
                ? "my_computer".equals(i.getArgument(1)) && "bob".equals(i.getArgument(2)) : "cloud".equals(i.getArgument(1)));
        when(placement.place(org.mockito.ArgumentMatchers.eq("chats"), anyString(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("bob"), org.mockito.ArgumentMatchers.eq("my_computer"))).thenReturn("bob-pc");
        chat.setPlacement(placement);
        chat.setRunLocations(locations);

        ChatSession bobs = TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus", false, "bob"));
        assertThat(bobs.workspaceDir()).isEqualTo("bob-pc");
        assertThat(bobs.reason()).isEqualTo(ChatSession.PLACE);
        assertThat(TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus", false, "bob")).id()).isEqualTo(bobs.id());

        ChatSession alices = TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus", false, "alice"));
        assertThat(alices.workspaceDir()).as("back to the cloud workspace it had").isEqualTo("/tmp/ws");
        assertThat(alices.id()).isNotIn("old", bobs.id());
    }

    /** v0.4 §7: the CLIs on their own computer that run here are theirs to pick there, key or none. */
    @Test
    void theClisOnTheirOwnComputerAreOfferedAsTheirOwnModels() {
        com.superagent.core.chat.AgentRunner qoder = mock(com.superagent.core.chat.AgentRunner.class);
        when(qoder.type()).thenReturn(AgentType.QODER);
        when(qoder.runsOnOwnSignIn()).thenReturn(true);
        ChatService withQoder = new ChatService(store, null, mock(SettingsService.class), null, null, null, null, memory,
                runLog, List.of(qoder), mock(com.superagent.runtime.mcp.McpGrants.class), null, null, "/tmp/sa-long-session",
                "", "Read", false, 1000, false, "");
        com.superagent.worker.hub.WorkspacePlacement placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        when(placement.runnersOnTheirComputer("bob")).thenReturn(List.of("claude", "qoder"));
        when(placement.modelsOnTheirComputer("bob", "qoder")).thenReturn(List.of("GLM-5.4"));
        withQoder.setPlacement(placement);

        // claude has no runner here; qoder: its account's default, then each model the account there lists.
        assertThat(withQoder.ownComputerModels("bob")).extracting(m -> m.id()).containsExactly("local:qoder", "local:qoder/GLM-5.4");
        assertThat(withQoder.ownComputerModels("bob")).allSatisfy(m ->
                assertThat(m.tier()).isEqualTo(com.superagent.api.provider.ChatModelsDto.OWN_COMPUTER));
        assertThat(withQoder.ownComputerModels("alice")).isEmpty();

        assertThat(com.superagent.api.provider.ChatModelsDto.localCli("local:qoder/GLM-5.4")).isEqualTo("qoder");
        assertThat(com.superagent.api.provider.ChatModelsDto.localModel("local:qoder/GLM-5.4")).isEqualTo("GLM-5.4");
        assertThat(com.superagent.api.provider.ChatModelsDto.localModel("local:qoder")).isNull(); // the account's default
        assertThat(com.superagent.api.provider.ChatModelsDto.localCli("opus")).isNull();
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
