package com.superagent.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.api.task.TaskCardDto;
import com.superagent.core.chat.ChatMessage;
import com.superagent.core.chat.ChatStore;
import com.superagent.core.chat.MessageRole;
import com.superagent.core.error.ConflictException;
import com.superagent.core.error.NotFoundException;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.runtime.mcp.McpToolProvider;
import com.superagent.runtime.mcp.McpToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

import static com.superagent.runtime.mcp.McpTools.opt;
import static com.superagent.runtime.mcp.McpTools.props;
import static com.superagent.runtime.mcp.McpTools.req;
import static com.superagent.runtime.mcp.McpTools.require;
import static com.superagent.runtime.mcp.McpTools.strOrNull;
import static com.superagent.runtime.mcp.McpTools.tool;

/**
 * Lets the user answer a task from the chat they're in. The model says which task the user means; what reaches the
 * task is the user's own words of this turn, checked here, so nothing it writes itself can ever be the answer.
 */
@Component
class TaskReplyMcpTools implements McpToolProvider {

    private final TaskService tasks;
    private final ChatStore chats;

    TaskReplyMcpTools(TaskService tasks, ChatStore chats) {
        this.tasks = tasks;
        this.chats = chats;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.CHAT, McpGrants.Kind.SUPER);
    }

    @Override
    public List<ObjectNode> tools() {
        return List.of(tool("task_reply", "把用户这条消息转给正在等他回复的任务（确认、修改意见、怎么处理）。只能转用户这一轮的原话："
                        + "你只负责判断他说的是哪个任务；平台会核对，你自己写的内容不算数，也不能替他确认。"
                        + "有几个任务在等、分不清说的是哪个时，先问用户，不要猜。",
                props(req("task_id", "string", "任务 id"),
                        opt("quote", "string", "整条消息都是对这个任务说的就不填；用户一条消息说了几件事时，填其中属于这个任务的整句，一字不差"),
                        opt("note", "string", "可选，补充说明原话指的是什么（比如「选 2」的 2 是什么）。只作参考，不构成用户的意见")),
                "task_id"));
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        if (grant.sessionId() == null) {
            throw new McpToolException("只能在和用户的对话里转他的话；后台处理不能回复，等用户自己说。");
        }
        String id = require(args, "task_id");
        try {
            TaskCardDto.Question asked = tasks.askedOf(id, grant.owner());
            if (asked == null) {
                throw new McpToolException("这个任务现在没有在等用户回复（可能已经在别处回复过了）。");
            }
            ChatMessage said = lastWords(grant);
            if (asked.askedAt() != null && said.createdAt().isBefore(asked.askedAt())) {
                throw new McpToolException("任务的问题在用户说这句话之后更新了，这句话不能算作对它的回复。把最新的问题告诉用户，请他再说一次：\n"
                        + asked.text());
            }
            UserWords words = UserWords.of(said.content(), strOrNull(args, "quote"));
            tasks.replyInWords(id, grant.owner(), asked.id(), words, strOrNull(args, "note"));
        } catch (NotFoundException e) {
            throw new McpToolException("没有这个任务，或者它不是这位用户发起的：只有发起人能回复。");
        } catch (IllegalArgumentException | ConflictException e) {
            throw new McpToolException(e.getMessage());
        }
        return McpToolResult.ok("已把用户的原话转给任务。用一句话告诉用户已转达，任务的后续会自动显示。");
    }

    /** What the user said this turn: the newest message of theirs in this conversation. */
    private ChatMessage lastWords(McpGrants.Grant grant) {
        List<ChatMessage> all = chats.listMessages(grant.sessionId());
        for (int i = all.size() - 1; i >= 0; i--) {
            ChatMessage m = all.get(i);
            if (m.role() == MessageRole.USER) {
                if (!grant.owner().equals(m.author())) {
                    break; // someone else spoke: their words aren't this user's
                }
                return m;
            }
        }
        throw new McpToolException("这一轮没有找到用户说的话。");
    }
}
