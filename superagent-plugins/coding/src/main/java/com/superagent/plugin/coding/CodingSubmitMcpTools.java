package com.superagent.plugin.coding;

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
 * A coding task's agent hands its spec and its delivery note to the platform (v0.4 §8): the platform keeps them on the
 * task, never reads them from the workspace, which may be on another machine or gone. Kept as the task's notes under
 * names of their own; the harness takes what was handed in during the turn, else the turn's reply.
 */
@Component
public class CodingSubmitMcpTools implements McpToolProvider {

    static final String SPEC_NOTE = "编码·规格", DELIVERY_NOTE = "编码·交付说明";
    static final List<String> TOOLS = List.of("mcp__superagent__spec_submit", "mcp__superagent__delivery_submit");
    static final int MAX_CHARS = 20_000;

    private final ObjectProvider<TaskNoteStore> store;

    public CodingSubmitMcpTools(ObjectProvider<TaskNoteStore> store) {
        this.store = store;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.TASK);
    }

    @Override
    public List<ObjectNode> tools() {
        return List.of(
                tool("spec_submit", "编码任务【规格】这一步写完后，把整份规格交给平台（按要求的格式：目标、不做、验收标准、验证命令、实现思路）。"
                                + "平台只认这里交上来的规格，不读你工作区里的文件。改了就整份再交一次。",
                        props(req("content", "string", "整份规格（Markdown，用要求的二级标题）")), "content"),
                tool("delivery_submit", "编码任务【开发】做完后，把交付说明交给平台：改了哪些文件、没做到的验收标准、自测结果。"
                                + "审查和验收看这里交上来的说明。",
                        props(req("content", "string", "交付说明（Markdown，10 行以内）")), "content"));
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        String note = switch (name) {
            case "spec_submit" -> SPEC_NOTE;
            case "delivery_submit" -> DELIVERY_NOTE;
            default -> throw new McpToolException("Unknown tool: " + name);
        };
        TaskNoteStore notes = store.getIfAvailable();
        if (notes == null || grant.taskId() == null) {
            throw new McpToolException("只有编码任务能交" + (note.equals(SPEC_NOTE) ? "规格" : "交付说明"));
        }
        String content = require(args, "content").strip();
        if (content.isEmpty()) {
            throw new McpToolException("内容是空的");
        }
        if (content.length() > MAX_CHARS) {
            throw new McpToolException("太长（" + content.length() + " 字，上限 " + MAX_CHARS + "）：写短一些");
        }
        notes.put(grant.taskId(), note, content);
        return McpToolResult.ok("已交给平台（" + content.length() + " 字）。");
    }
}
