package com.superagent.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.agent.AgentGroupService;
import com.superagent.agent.AgentService;
import com.superagent.api.task.CreateTaskRequest;
import com.superagent.api.task.TaskDto;
import com.superagent.core.agent.Agent;
import com.superagent.core.agent.AgentKind;
import com.superagent.core.agent.AgentStatus;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.skills.SkillService;
import com.superagent.task.TaskService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An agent sees only the speaker's own agents and hands work to one of them, never to itself or to someone else's;
 * the doer runs it and the result comes back to the chat it was handed off from.
 */
class AgentHandoffMcpToolsTest {

    private final AgentService agents = mock(AgentService.class);
    private final TaskService tasks = mock(TaskService.class);
    private final SkillService skills = mock(SkillService.class);
    private final AgentGroupService groups = mock(AgentGroupService.class);
    private final AgentHandoffMcpTools tools = new AgentHandoffMcpTools(agents, tasks, skills, groups);
    private final ObjectMapper json = new ObjectMapper();
    // Ada talks to her project's lead agent ("lead"); the lead belongs to the project owner, not to her.
    private final McpGrants.Grant chat = new McpGrants.Grant("t", McpGrants.Kind.CHAT, "ada", null, "lead", "s1", "m1", null);

    @Test
    void handsWorkToTheSpeakersOwnAgentAndOnlyTo() throws Exception {
        when(agents.owned("ada")).thenReturn(List.of(agent("sa", "SuperAgent", AgentKind.SUPER), agent("writer", "写作助手", AgentKind.STANDARD)));
        when(groups.groupNames("ada")).thenReturn(Map.of("writer", "日常"));
        when(skills.list("ada")).thenReturn(List.of());
        when(skills.agentSkillIds(anyString())).thenReturn(List.of());

        String listed = tools.call(chat, "agent_list", json.createObjectNode()).text();
        assertThat(listed).contains("writer", "写作助手", "分组 日常", "每周整理周报").doesNotContain("SuperAgent");

        TaskDto made = mock(TaskDto.class);
        when(made.id()).thenReturn("t9");
        when(made.title()).thenReturn("写周报");
        when(tasks.handOff(any(), eq("ada"), eq("writer"), eq("lead"), eq("s1"), eq("m1"), isNull())).thenReturn(made);
        String done = tools.call(chat, "agent_handoff", json.readTree(
                "{\"agent_id\":\"writer\",\"title\":\"写周报\",\"brief\":\"本周进展\",\"kind\":\"general\"}")).text();
        assertThat(done).contains("已交给「写作助手」", "t9");
        ArgumentCaptor<CreateTaskRequest> req = ArgumentCaptor.forClass(CreateTaskRequest.class);
        verify(tasks).handOff(req.capture(), eq("ada"), eq("writer"), eq("lead"), eq("s1"), eq("m1"), isNull());
        assertThat(req.getValue().title()).isEqualTo("写周报");

        // Not to itself, and not to an agent that isn't the speaker's own (the SuperAgent included).
        for (String to : List.of("lead", "bobs-agent", "sa")) {
            assertThatThrownBy(() -> tools.call(chat, "agent_handoff", json.readTree(
                    "{\"agent_id\":\"" + to + "\",\"title\":\"x\",\"brief\":\"y\",\"kind\":\"general\"}")))
                    .isInstanceOf(McpToolException.class);
        }
        verify(tasks, never()).handOff(any(), anyString(), eq("bobs-agent"), anyString(), anyString(), anyString(), any());
        assertThat(tools.kinds()).containsExactly(McpGrants.Kind.CHAT); // never from a task: a handed-off task can't hand on
    }

    private static Agent agent(String id, String name, AgentKind kind) {
        Instant now = Instant.now();
        return new Agent(id, name, "🤖", null, "每周整理周报", null, AgentStatus.ACTIVE, "ada", kind, now, now);
    }
}
