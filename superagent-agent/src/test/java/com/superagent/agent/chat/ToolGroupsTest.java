package com.superagent.agent.chat;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Which tools a SuperAgent chat turn carries: the task ones, and those of what the message is about. */
class ToolGroupsTest {

    private ChatService chat() {
        return new ChatService(null, null, null, null, null, null, null, null, null, java.util.List.of(), null, null, null,
                "/tmp/sa-tools", "", "Read", false, 1000, false, "");
    }

    @Test
    void aGreetingCarriesTheTaskToolsOnly() {
        Set<String> tools = chat().toolsForTurn("s1", "你好");
        assertThat(tools).containsExactlyInAnyOrderElementsOf(ChatService.CORE_TOOLS);
        assertThat(tools).doesNotContain("file_", "skill_", "feishu_doc_");
    }

    @Test
    void aMessageAboutFilesBringsTheFileGroupAndFollowUpsKeepIt() {
        ChatService chat = chat();
        assertThat(chat.toolsForTurn("s2", "帮我看看那个文件")).contains("file_", "start_task");
        assertThat(chat.toolsForTurn("s2", "那就按这个来")).contains("file_"); // the follow-up keeps what it needs
        chat.toolsForTurn("s2", "还有别的吗");
        chat.toolsForTurn("s2", "嗯");
        Set<String> later = chat.toolsForTurn("s2", "嗯嗯");
        assertThat(later).doesNotContain("file_"); // three turns on, it goes again
    }

    @Test
    void eachGroupFollowsItsOwnWords() {
        ChatService chat = chat();
        assertThat(chat.toolsForTurn("s3", "每天九点整理一次")).contains("list_automations");
        assertThat(chat.toolsForTurn("s4", "这个需求做完了吗")).contains("requirement_");
        assertThat(chat.toolsForTurn("s5", "发个飞书文档")).contains("feishu_doc_");
        assertThat(chat.toolsForTurn("s6", "看下收件箱")).contains("inbox_", "todo_");
    }

    @Test
    void aGrantWithoutASetOffersEverythingAndOneWithASetOffersOnlyItsPrefixes() {
        var all = new com.superagent.runtime.mcp.McpGrants.Grant("t", com.superagent.runtime.mcp.McpGrants.Kind.SUPER,
                "ada", null, null, null, null, null);
        assertThat(all.offers("anything")).isTrue();
        var some = new com.superagent.runtime.mcp.McpGrants.Grant("t", com.superagent.runtime.mcp.McpGrants.Kind.SUPER,
                "ada", null, null, null, null, null, Set.of("create_task", "file_"));
        assertThat(some.offers("create_task")).isTrue();
        assertThat(some.offers("file_read")).isTrue();
        assertThat(some.offers("skill_list")).isFalse();
    }
}
