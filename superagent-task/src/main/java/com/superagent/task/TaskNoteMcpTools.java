package com.superagent.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.core.task.TaskNoteStore;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.runtime.mcp.McpToolProvider;
import com.superagent.runtime.mcp.McpToolResult;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

import static com.superagent.runtime.mcp.McpTools.props;
import static com.superagent.runtime.mcp.McpTools.req;
import static com.superagent.runtime.mcp.McpTools.require;
import static com.superagent.runtime.mcp.McpTools.tool;

/**
 * A task run hands in what it noted along the way (v0.4 §3): the material it gathered, its evidence log. The platform's
 * checks and reviewers read these; its workspace is the agent's own and may be gone by then.
 */
@Component
public class TaskNoteMcpTools implements McpToolProvider {

    /** As the CLI sees it, for a task run's allowlist. */
    public static final List<String> ALLOWED = List.of("mcp__superagent__notes_submit");
    static final int MAX_CHARS = 60_000;

    private final ObjectProvider<TaskNoteStore> store;

    public TaskNoteMcpTools(ObjectProvider<TaskNoteStore> store) {
        this.store = store;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.TASK);
    }

    @Override
    public List<ObjectNode> tools() {
        return List.of(tool("notes_submit", "交一份过程笔记给平台（不是交付物，不进用户的「文件」）：收集的资料、证据日志、调研结果等。"
                        + "平台核对数字和证据、审稿人看笔记，都只看这里交上来的，不看你工作区里的文件。同名再交一次会整份替换，所以每次交完整的内容。",
                props(req("name", "string", "笔记名，按工作说明里的叫法，如 资料、证据、调研"),
                        req("content", "string", "笔记的完整内容（Markdown）")),
                "name", "content"));
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        if (!"notes_submit".equals(name)) {
            throw new McpToolException("Unknown tool: " + name);
        }
        TaskNoteStore notes = store.getIfAvailable();
        if (notes == null || grant.taskId() == null) {
            throw new McpToolException("这里交不了笔记");
        }
        String note = noteName(require(args, "name"));
        String content = require(args, "content");
        if (content.length() > MAX_CHARS) {
            throw new McpToolException("笔记太长（" + content.length() + " 字，上限 " + MAX_CHARS + "）：只留核对要用的事实、数字和出处");
        }
        notes.put(grant.taskId(), note, content);
        return McpToolResult.ok("已交笔记「" + note + "」（" + content.length() + " 字）。");
    }

    /** "notes/证据.md" and "证据" are the same note: the name the work type gives it. */
    static String noteName(String given) {
        String n = given.strip().replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1);
        if (n.toLowerCase(java.util.Locale.ROOT).endsWith(".md")) {
            n = n.substring(0, n.length() - 3);
        }
        n = n.strip();
        if (n.isEmpty() || n.length() > 64) {
            throw new McpToolException("笔记名要 1~64 个字");
        }
        return n;
    }
}
