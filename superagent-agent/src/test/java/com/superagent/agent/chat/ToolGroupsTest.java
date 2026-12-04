package com.superagent.agent.chat;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Which tools a SuperAgent chat turn carries: its everyday work, plus the rare groups when the message is about them. */
class ToolGroupsTest {

    private ChatService chat() {
        return new ChatService(null, null, null, null, null, null, null, null, null, java.util.List.of(), null, null, null,
                "/tmp/sa-tools", "", "Read", false, 1000, false, "");
    }

    @Test
    void everydayWorkToolsAreAlwaysThere() {
        Set<String> tools = chat().toolsForTurn("s1", "你好");
        // Tasks, files, skills, requirements, the inbox, colleagues: leaving any out made the agent say it couldn't.
        assertThat(tools).contains("start_task", "file_", "skill_", "requirement_", "inbox_", "todo_", "collab_");
        // The rare, heavy groups wait for a message about them.
        assertThat(tools).doesNotContain("feishu_doc_", "dingtalk_doc_", "worktype_", "list_automations");
    }

    @Test
    void aMessageAboutDocumentsBringsThatGroupAndFollowUpsKeepIt() {
        ChatService chat = chat();
        assertThat(chat.toolsForTurn("s2", "看下那份飞书文档")).contains("feishu_doc_", "dingtalk_doc_");
        assertThat(chat.toolsForTurn("s2", "那就按这个来")).contains("feishu_doc_"); // the follow-up keeps what it needs
        chat.toolsForTurn("s2", "还有别的吗");
        chat.toolsForTurn("s2", "嗯");
        Set<String> later = chat.toolsForTurn("s2", "嗯嗯");
        assertThat(later).doesNotContain("feishu_doc_"); // three turns on, it goes again
    }

    @Test
    void eachRareGroupFollowsItsOwnWords() {
        ChatService chat = chat();
        assertThat(chat.toolsForTurn("s3", "每天九点整理一次")).contains("list_automations");
        assertThat(chat.toolsForTurn("s4", "这个文体改成演讲稿")).contains("worktype_");
        assertThat(chat.toolsForTurn("s5", "发个钉钉文档")).contains("dingtalk_doc_");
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
