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
 * switch to another CLI (or a workspace that can't take runs), repeated failures, or a context the CLI couldn't compact.
 */
class LongSessionTest {

    @Test
    void aChatTurnWritesTheWorkersAllowedDirectoriesWhateverProjectTheAgentIsIn() {
        var placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        chat.setPlacement(placement);
        when(placement.chatWriteDirs("/tmp/ws", "alice")).thenReturn(List.of("/allowed/dir"));
        assertThat(TenantContext.call("A", () -> chat.chatRepositories(agent, sessions.get(0), "alice")))
                .containsExactly("/allowed/dir");

        // A machine with no allowed directories set: the turn writes only its workspace, and says why.
        when(placement.chatWriteDirs("/tmp/ws", "bob")).thenReturn(List.of());
        assertThat(TenantContext.call("A", () -> chat.chatRepositories(agent, sessions.get(0), "bob"))).isEmpty();
        assertThat(TenantContext.call("A", () -> chat.chatRepositoryAccess(agent, sessions.get(0), "bob")).reason())
                .contains("没有设置允许 Agent 修改的目录");
    }

    private final List<ChatSession> sessions = new ArrayList<>();
    private final List<ChatMessage> messages = new ArrayList<>();
    private final ChatStore store = mock(ChatStore.class);
    private final AgentLogService runLog = mock(AgentLogService.class);
    private boolean modelChanged;
    private final com.superagent.platform.provider.ProviderService providers =
            mock(com.superagent.platform.provider.ProviderService.class);

    private ChatService chatsWith(String... clis) {
        List<com.superagent.core.chat.AgentRunner> rs = new ArrayList<>();
        for (String cli : clis) {
            var r = mock(com.superagent.core.chat.AgentRunner.class);
            when(r.type()).thenReturn(AgentType.fromString(cli));
            rs.add(r);
        }
        return new ChatService(store, null, mock(SettingsService.class), providers, null, null, null, memory, runLog, rs,
                mock(com.superagent.runtime.mcp.McpGrants.class), null, null, "/tmp/sa-long-session", "", "Read", false, 1000,
                false, "");
    }

    private final AgentMemoryService memory = new AgentMemoryService(null, store, null, null, null, null, null, null, null, List.of(),
            10, 2, 30, 3, "Asia/Shanghai", 10, 60000, runLog) {
        @Override public String lastModel(String agentId) { return "opus"; }
        @Override public boolean modelChanged(String agentId, String model) { return modelChanged; }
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
    void switchingModelOnTheSameCliKeepsTheSession() {
        modelChanged = true;
        when(providers.cliFor("opus")).thenReturn(java.util.Optional.of("claude"));
        when(providers.cliFor("sonnet")).thenReturn(java.util.Optional.of("claude"));
        ChatService onClaude = chatsWith("claude");
        var placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        when(placement.fits(anyString(), anyString(), any())).thenReturn(true);
        when(placement.usable("/tmp/ws")).thenReturn(true);
        onClaude.setPlacement(placement);

        ChatSession same = TenantContext.call("A", () -> onClaude.sessionForTurn(agent, "sonnet"));
        assertThat(same.id()).as("same CLI resumes the conversation on the new model").isEqualTo("old");
        assertThat(same.model()).isEqualTo("sonnet");
        assertThat(same.workspaceDir()).isEqualTo("/tmp/ws");
        assertThat(sessions).hasSize(1);
        org.mockito.Mockito.verify(store).updateSession(org.mockito.ArgumentMatchers.argThat(
                s -> s != null && "old".equals(s.id()) && "sonnet".equals(s.model())));
    }

    @Test
    void switchingModelOnTheSameCliMovesAnUnusableOldWorkspaceToAWorker() {
        modelChanged = true;
        when(providers.cliFor("opus")).thenReturn(java.util.Optional.of("claude"));
        when(providers.cliFor("sonnet")).thenReturn(java.util.Optional.of("claude"));
        ChatService onClaude = chatsWith("claude");
        var placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        when(placement.fits(anyString(), anyString(), any())).thenReturn(true);
        when(placement.usable("/tmp/ws")).thenReturn(false);
        when(placement.place(org.mockito.ArgumentMatchers.eq("chats"), anyString(), org.mockito.ArgumentMatchers.isNull(),
                any(), anyString())).thenReturn("worker:embedded:/new-workspace");
        onClaude.setPlacement(placement);
        messages.add(new ChatMessage("m1", "old", MessageRole.USER, "之前的讨论", Instant.now()));

        ChatSession fresh = TenantContext.call("A", () -> onClaude.sessionForTurn(agent, "sonnet"));
        assertThat(fresh.workspaceDir()).isEqualTo("worker:embedded:/new-workspace");
        assertThat(fresh.reason()).isEqualTo(ChatSession.MACHINE);
        assertThat(fresh.agentSessionId()).isNull();
        assertThat(store.listMessages("old")).extracting(ChatMessage::content).containsExactly("之前的讨论");
    }

    @Test
    void switchingToAnotherCliStartsANewSession() {
        modelChanged = true;
        when(providers.cliFor("opus")).thenReturn(java.util.Optional.of("claude"));
        when(providers.cliFor("codex-mini")).thenReturn(java.util.Optional.of("codex"));
        ChatService twoClis = chatsWith("claude", "codex");
        var placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        when(placement.fits(anyString(), anyString(), any())).thenReturn(true);
        when(placement.usable("/tmp/ws")).thenReturn(true);
        twoClis.setPlacement(placement);

        ChatSession fresh = TenantContext.call("A", () -> twoClis.sessionForTurn(agent, "codex-mini"));
        assertThat(fresh.id()).isNotEqualTo("old");
        assertThat(fresh.reason()).isEqualTo(ChatSession.MODEL_CHANGED);
        assertThat(fresh.model()).isEqualTo("codex-mini");
        assertThat(fresh.workspaceDir()).isEqualTo("/tmp/ws");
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
     * A company that runs everything on its employees' computers has no model of its own: a conversation on someone's
     * own computer then defaults to the CLI there (its sign-in, its default model) instead of being refused.
     */
    @Test
    void withNoCompanyModelAConversationOnTheirOwnComputerRunsOnTheCliThere() {
        com.superagent.core.chat.AgentRunner qoder = mock(com.superagent.core.chat.AgentRunner.class);
        when(qoder.type()).thenReturn(AgentType.QODER);
        when(qoder.runsOnOwnSignIn()).thenReturn(true);
        ChatService onPcs = new ChatService(store, null, mock(SettingsService.class), null, null, null, null, memory,
                runLog, List.of(qoder), mock(com.superagent.runtime.mcp.McpGrants.class), null, null, "/tmp/sa-long-session",
                "", "Read", false, 1000, false, "");
        com.superagent.core.provider.ModelRouter none = mock(com.superagent.core.provider.ModelRouter.class);
        when(none.chatModels()).thenReturn(List.of());
        onPcs.setModelRouter(none);
        com.superagent.worker.hub.WorkspacePlacement placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        when(placement.runnersOnTheirComputer(anyString())).thenReturn(List.of("qoder"));
        onPcs.setPlacement(placement);
        com.superagent.worker.hub.RunLocations locations = mock(com.superagent.worker.hub.RunLocations.class);
        when(locations.forAgent("bob", "a1")).thenReturn("my_computer");
        when(locations.forAgent("alice", "a1")).thenReturn("cloud");
        onPcs.setRunLocations(locations);

        assertThat(onPcs.resolveModel(agent, "bob")).isEqualTo("local:qoder");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> onPcs.resolveModel(agent, "alice"))
                .as("in the cloud: still the company's models only")
                .isInstanceOf(com.superagent.core.error.ForbiddenException.class).hasMessageContaining("没有可用的大模型");

        when(locations.forAgent("carl", "a1")).thenReturn("my_computer");
        when(placement.runnersOnTheirComputer("carl")).thenReturn(List.of());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> onPcs.resolveModel(agent, "carl"))
                .as("set to his computer, which isn't online: says so, not that the company has no models")
                .isInstanceOf(com.superagent.worker.hub.MyComputerOfflineException.class).hasMessageContaining("你的电脑不在线");
    }

    /**
     * A model on the company's list (key added, model listed, switched on) is offered in the composer before the
     * background check has probed it: the conversation must run on it too, not refuse for want of a key.
     */
    @Test
    void aModelOnTheCompanyListRunsBeforeItsBackgroundCheckAnswered() {
        com.superagent.platform.provider.ProviderService providers = mock(com.superagent.platform.provider.ProviderService.class);
        when(providers.cliFor("deepseek-flash")).thenReturn(java.util.Optional.empty()); // listed, not probed yet
        when(providers.canAuthenticate("deepseek")).thenReturn(true);
        ChatService listed = new ChatService(store, null, mock(SettingsService.class), providers, null, null, null, memory,
                runLog, List.of(), mock(com.superagent.runtime.mcp.McpGrants.class), null, null, "/tmp/sa-long-session",
                "", "Read", false, 1000, false, "");
        com.superagent.core.provider.ModelRouter router = mock(com.superagent.core.provider.ModelRouter.class);
        when(router.chatModels()).thenReturn(List.of("deepseek-flash"));
        when(router.cliFor("deepseek-flash")).thenReturn(java.util.Optional.of("deepseek"));
        listed.setModelRouter(router);

        assertThat(listed.resolveModel(agent, "alice")).isEqualTo("deepseek-flash");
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

        // Bob talked to it on his computer meanwhile.
        messages.add(new ChatMessage("b1", bobs.id(), MessageRole.USER, "接口改成分页", Instant.now(), "bob"));
        messages.add(new ChatMessage("b2", bobs.id(), MessageRole.ASSISTANT, "好的，已改成分页", Instant.now()));
        sessions.set(sessions.indexOf(bobs), bobs.touched());

        ChatSession alices = TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus", false, "alice"));
        assertThat(alices.id()).as("back to her own conversation in the cloud, its CLI context intact, not a new one")
                .isEqualTo("old");
        assertThat(sessions).hasSize(2);
        assertThat(memory.missedSince(alices, who -> who.equals("bob") ? "Bob" : who))
                .as("what Bob and the agent said meanwhile comes with her message")
                .contains("[Bob]：接口改成分页", "好的，已改成分页");
        assertThat(memory.missedSince(bobs.touched(), who -> who)).as("nothing new for Bob").isNull();
    }

    /** In the cloud every speaker's turn shares the one conversation and its workspace. */
    @Test
    void eachSpeakersTurnUsesTheSharedWorkerPool() {
        com.superagent.worker.hub.WorkspacePlacement placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        when(placement.usable(anyString())).thenReturn(true);
        when(placement.fits(anyString(), anyString(), any())).thenAnswer(i -> "cloud".equals(i.getArgument(1)));
        chat.setPlacement(placement);

        ChatSession bobs = TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus", false, "bob"));
        assertThat(bobs.workspaceDir()).isEqualTo("/tmp/ws");
        assertThat(bobs.reason()).isEqualTo(ChatSession.FIRST);
        org.mockito.Mockito.verify(placement).fits("/tmp/ws", "cloud", "bob");
        assertThat(TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus", false, "bob")).id()).isEqualTo(bobs.id());

        ChatSession alices = TenantContext.call("A", () -> chat.sessionForTurn(agent, "opus", false, "alice"));
        assertThat(alices.workspaceDir()).isEqualTo("/tmp/ws");
        assertThat(alices.id()).isEqualTo(bobs.id());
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

    /** {@code local:<cli>} is the account's default there; {@code local:<cli>/<model>} one model its account lists. */
    @Test
    void aLocalModelIdNamesItsCliAndModel() {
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

    /** A project's agent keeps a new chat session (first, rotated or failed over) in the project's own sandbox. */
    @Test
    void aProjectAgentsNewChatSessionStartsInTheProjectsSandbox() {
        ChatService onClaude = chatsWith("claude");
        var placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        when(placement.placeInProject(org.mockito.ArgumentMatchers.eq("p1"), org.mockito.ArgumentMatchers.eq("chats"),
                anyString(), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("alice"),
                anyString())).thenReturn("worker:embedded:/data/sandboxes/A/projects/p1/work/chats/new");
        onClaude.setPlacement(placement);
        var projects = mock(com.superagent.core.project.ProjectAccess.class);
        when(projects.projectOfAgent("a2")).thenReturn(java.util.Optional.of("p1"));
        onClaude.setProjects(projects);
        Agent lead = new Agent("a2", "Alpha Lead", null, null, null, null, AgentStatus.ACTIVE, "alice",
                AgentKind.STANDARD, Instant.now(), Instant.now());

        ChatSession fresh = TenantContext.call("A", () -> onClaude.sessionForTurn(lead, "opus"));

        assertThat(fresh.workspaceDir()).isEqualTo("worker:embedded:/data/sandboxes/A/projects/p1/work/chats/new");
        org.mockito.Mockito.verify(placement).placeInProject(org.mockito.ArgumentMatchers.eq("p1"),
                org.mockito.ArgumentMatchers.eq("chats"), anyString(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("alice"), anyString());
        org.mockito.Mockito.verify(placement, org.mockito.Mockito.never()).place(anyString(), anyString(),
                org.mockito.ArgumentMatchers.any(), any(), anyString());
    }

    /** The project SuperAgent's command-queue rounds get their detached session in the project's sandbox too. */
    @Test
    void aProjectCommandQueueSessionStartsInTheProjectsSandbox() {
        ChatService onClaude = chatsWith("claude");
        var placement = mock(com.superagent.worker.hub.WorkspacePlacement.class);
        when(placement.placeInProject(org.mockito.ArgumentMatchers.eq("p1"), org.mockito.ArgumentMatchers.eq("chats"),
                org.mockito.ArgumentMatchers.eq("side-1"), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("alice"), anyString()))
                .thenReturn("worker:embedded:/data/sandboxes/A/projects/p1/work/chats/side-1");
        onClaude.setPlacement(placement);

        ChatSession session = TenantContext.call("A", () -> onClaude.ensureDetachedSession("side-1",
                "项目 SuperAgent · 指令队列", "alice", "p1"));

        assertThat(session.workspaceDir()).contains("projects/p1");
        org.mockito.Mockito.verify(placement).placeInProject(org.mockito.ArgumentMatchers.eq("p1"),
                org.mockito.ArgumentMatchers.eq("chats"), org.mockito.ArgumentMatchers.eq("side-1"),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("alice"), anyString());
    }
}
