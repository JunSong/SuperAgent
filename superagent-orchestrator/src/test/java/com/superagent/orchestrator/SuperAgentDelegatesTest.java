package com.superagent.orchestrator;

import com.superagent.runtime.mcp.McpGrants;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The SuperAgent hands work to its team: its chat can manage files and delegate, but not make things itself. */
class SuperAgentDelegatesTest {

    @Test
    void theChatCanDelegateAndManageFilesButNotProduceThem() {
        assertThat(SuperAgentService.CHAT_TOOLS).contains("mcp__superagent__start_task", "mcp__superagent__assign_task", "mcp__superagent__hire_member",
                "mcp__superagent__file_find", "mcp__superagent__file_read", "mcp__superagent__file_delete");
        assertThat(SuperAgentService.CHAT_TOOLS).doesNotContain("mcp__superagent__file_write",
                "mcp__" + McpGrants.FILES_SERVER + "__file_push");
        assertThat(McpGrants.WORK_TOOLS).contains("mcp__superagent__file_write", "mcp__" + McpGrants.FILES_SERVER + "__file_pull")
                .doesNotContain("mcp__superagent__file_delete");
    }

    @Test
    void backgroundRoundsKeepTheirHandsOffFilesAndExternalOnesOffTheTeam() {
        assertThat(SuperAgentService.BACKGROUND_TOOLS).noneMatch(t -> t.contains("__file_") || t.endsWith("start_task"));
        assertThat(SuperAgentService.EXTERNAL_ROUND_TOOLS).doesNotContain("mcp__superagent__assign_task",
                "mcp__superagent__hire_member");
    }

    @Test
    void theChatSetsUpAutomationsButItsBackgroundCannot() {
        assertThat(SuperAgentService.CHAT_TOOLS).contains("mcp__superagent__create_automation", "mcp__superagent__list_automations");
        assertThat(SuperAgentService.BACKGROUND_TOOLS).noneMatch(t -> t.contains("automation"));

        var tools = new SuperAgentAutomationTools(new com.superagent.task.automation.AutomationMcpTools(
                org.mockito.Mockito.mock(com.superagent.task.automation.AutomationService.class)));
        // One get_current_time per run: the SuperAgent's own.
        assertThat(tools.tools()).extracting(t -> t.path("name").asText()).contains("create_automation")
                .doesNotContain("get_current_time");
        var background = new McpGrants.Grant("t", McpGrants.Kind.SUPER, "ada", null, "sa", null, null, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tools.call(background, "list_automations",
                new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()))
                .isInstanceOf(com.superagent.runtime.mcp.McpToolException.class);
    }

    @Test
    void theChatPromptSaysToDelegate() {
        String prompt = SuperAgentPrompts.chat(6);
        // It chats by default; work that takes reading, producing or time becomes a task, only after the user confirms it.
        assertThat(prompt).contains("默认就是聊天", "可能运行很久", "绝不跳过确认直接建", "任务参数", "执行者", "目前尚未创建任务",
                "理解一下，后面会用到", "start_task", "propose_plan", "确认执行").doesNotContain("%d", "%1$s");
        assertThat(SuperAgentPrompts.TURN_CHECK).contains("start_task", "绝不建任务", "直接列任务参数");
        assertThat(SuperAgentPrompts.background(6)).contains("propose_plan");
    }

    @Test
    void startingATaskIsForTheChatOnly() throws Exception {
        SuperAgentService service = org.mockito.Mockito.mock(SuperAgentService.class);
        SuperAgentTaskTools tools = new SuperAgentTaskTools(service);
        var args = new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"title\":\"做 PPT\",\"brief\":\"按风格做\",\"kind\":\"general\"}");
        var chat = new McpGrants.Grant("t", McpGrants.Kind.SUPER, "ada", null, "sa", "s", "m", null);
        var round = new McpGrants.Grant("t", McpGrants.Kind.SUPER, "ada", null, "sa", null, null, null);

        // The reply that starts it ("m") comes along, for the task card under it.
        org.mockito.Mockito.when(service.startTask("ada", null, "做 PPT", "按风格做", "m", "general", java.util.List.of(), null, CodeSpec.NONE)).thenReturn("t1");
        assertThat(tools.call(chat, "start_task", args).text()).contains("t1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tools.call(round, "start_task", args)).hasMessageContaining("聊天");
    }

    @Test
    void aTaskMustSayWhichKindItIs() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var kinds = com.superagent.task.TaskKinds.core();
        assertThat(kinds.require(json.readTree("{\"kind\":\" Worktype \"}"))).isEqualTo("worktype");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> kinds.require(json.readTree("{}")))
                .isInstanceOf(com.superagent.runtime.mcp.McpToolException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> kinds.require(json.readTree("{\"kind\":\"writing\"}")))
                .hasMessageContaining("worktype 或 general");
    }

    @Test
    void theUserCanSayWhichGroupAMemberGoesIn() throws Exception {
        SuperAgentService service = org.mockito.Mockito.mock(SuperAgentService.class);
        SuperAgentTools tools = new SuperAgentTools(service, null);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var chat = new McpGrants.Grant("t", McpGrants.Kind.SUPER, "ada", null, "sa", "s", "m", null);
        com.superagent.core.agent.Agent hired = org.mockito.Mockito.mock(com.superagent.core.agent.Agent.class);
        org.mockito.Mockito.when(hired.id()).thenReturn("a2");
        org.mockito.Mockito.when(hired.name()).thenReturn("小张");
        org.mockito.Mockito.when(service.hire("ada", "小张", "做调研", null, null, java.util.List.of(), "增长")).thenReturn(hired);
        org.mockito.Mockito.when(service.describePlace("ada", "a2")).thenReturn("分组：增长");

        var hire = json.readTree("{\"name\":\"小张\",\"persona\":\"做调研\",\"group\":\"增长\"}");
        assertThat(tools.call(chat, "hire_member", hire).text()).contains("小张", "分组：增长");

        // An existing member moves without a plan; "none" takes it out again; a group is required.
        org.mockito.Mockito.when(service.place("ada", "a2", "none")).thenReturn(hired);
        assertThat(tools.call(chat, "place_member", json.readTree("{\"id\":\"a2\",\"group\":\"none\"}")).text()).contains("已调整");
        assertThat(tools.call(chat, "place_member", json.readTree("{\"id\":\"a2\"}")).error()).isTrue();

        assertThat(SuperAgentService.CHAT_TOOLS).contains("mcp__superagent__place_member").doesNotContain("mcp__superagent__list_projects");
        assertThat(SuperAgentService.EXTERNAL_ROUND_TOOLS).doesNotContain("mcp__superagent__place_member"); // messages can't reorganize the team
    }
}
