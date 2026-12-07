package com.superagent.agent.chat;

import com.superagent.agent.log.AgentLogService;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.core.agent.AgentStore;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.ChatSession;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.chat.SessionStatus;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.provider.ModelRouter;
import com.superagent.core.tenant.TenantContext;
import com.superagent.platform.settings.SettingsService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A message refused before its turn starts (no model the company can run) leaves the agent free for the next one. */
class RefusedTurnTest {

    @Test
    void noModelToRunIsSaidEveryTimeNotTurnedIntoABusyAgent() {
        ChatStore store = mock(ChatStore.class);
        AgentStore agents = mock(AgentStore.class);
        Agent agent = new Agent("a1", "Ada", null, null, null, null, AgentStatus.ACTIVE, "alice", AgentKind.STANDARD,
                Instant.now(), Instant.now());
        when(agents.find("a1")).thenReturn(Optional.of(agent));
        when(store.findSession("s1")).thenReturn(Optional.of(new ChatSession("s1", "Ada", AgentType.CLAUDE, null, "/tmp/ws",
                "a1", SessionStatus.ACTIVE, Instant.now(), Instant.now())));
        ModelRouter none = mock(ModelRouter.class);
        when(none.chatModels()).thenReturn(List.of());
        ChatService chat = new ChatService(store, agents, mock(SettingsService.class), null, null, null, null, null,
                mock(AgentLogService.class), List.of(), mock(com.superagent.runtime.mcp.McpGrants.class), null,
                mock(com.superagent.core.user.UserStore.class),
                "/tmp/sa-refused-turn", "", "Read", false, 1000, false, "");
        chat.setModelRouter(none);

        TenantContext.run("A", () -> {
            for (int i = 0; i < 2; i++) { // the second time too: not "a reply is in progress"
                assertThatThrownBy(() -> chat.sendMessage("s1", "hi", List.of(), List.of(), "alice"))
                        .isInstanceOf(ForbiddenException.class).hasMessageContaining("没有可用的大模型");
            }
        });
    }
}
