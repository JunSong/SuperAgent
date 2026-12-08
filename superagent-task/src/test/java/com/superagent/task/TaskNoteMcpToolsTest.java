package com.superagent.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.task.TaskNoteStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A task run hands in its notes by name; "notes/证据.md" is the 证据 note; a chat has none to hand in. */
class TaskNoteMcpToolsTest {

    @Test
    void aTaskRunHandsInNotesByNameReplacingTheLast() throws Exception {
        Map<String, String> kept = new LinkedHashMap<>();
        TaskNoteStore store = new TaskNoteStore() {
            @Override public void put(String taskId, String name, String content) { kept.put(taskId + "/" + name, content); }
            @Override public Map<String, String> notes(String taskId) { return kept; }
        };
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("notes", store);
        TaskNoteMcpTools tools = new TaskNoteMcpTools(beans.getBeanProvider(TaskNoteStore.class));
        McpGrants grants = new McpGrants("http://127.0.0.1:1/mcp");
        ObjectMapper json = new ObjectMapper();

        McpGrants.Grant task = TenantContext.call("acme", () -> grants.openTask("bob", "t1", "/w"));
        tools.call(task, "notes_submit", json.readTree("{\"name\":\"notes/证据.md\",\"content\":\"### E1 | 代码 | a\"}"));
        tools.call(task, "notes_submit", json.readTree("{\"name\":\"证据\",\"content\":\"### E1 | 代码 | b\"}"));
        assertThat(kept).containsExactly(Map.entry("t1/证据", "### E1 | 代码 | b"));

        assertThatThrownBy(() -> tools.call(task, "notes_submit", json.readTree("{\"name\":\"x\",\"content\":\""
                + "字".repeat(TaskNoteMcpTools.MAX_CHARS + 1) + "\"}"))).isInstanceOf(McpToolException.class);
        McpGrants.Grant chat = TenantContext.call("acme", () -> grants.openChat("bob", "dev", "s1", "m1", "/w"));
        assertThatThrownBy(() -> tools.call(chat, "notes_submit", json.readTree("{\"name\":\"x\",\"content\":\"y\"}")))
                .isInstanceOf(McpToolException.class);
        assertThat(tools.kinds()).containsExactly(McpGrants.Kind.TASK);
    }
}
