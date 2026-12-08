package com.superagent.orchestrator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import static com.superagent.runtime.mcp.McpTools.requireOwner;
import static com.superagent.runtime.mcp.McpTools.strOrNull;
import static com.superagent.runtime.mcp.McpTools.tool;

/**
 * The way work leaves the chat: once the user and the SuperAgent have settled what to do, it starts as a task and
 * the chat is free again. The user just agreed to it there, so no plan card; changing the team still takes one.
 * Chat only: a background round reads third-party messages, which must not set work off.
 */
@Component
class SuperAgentTaskTools implements McpToolProvider {

    static final List<String> TOOLS = List.of("mcp__superagent__start_task", "mcp__superagent__coding_targets");

    private final SuperAgentService superAgent;

    private final com.superagent.task.TaskKinds kinds;

    SuperAgentTaskTools(SuperAgentService superAgent) {
        this(superAgent, com.superagent.task.TaskKinds.core());
    }

    @org.springframework.beans.factory.annotation.Autowired
    SuperAgentTaskTools(SuperAgentService superAgent, com.superagent.task.TaskKinds kinds) {
        this.kinds = kinds;
        this.superAgent = superAgent;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.SUPER);
    }

    @Override
    public List<ObjectNode> tools() {
        return List.of(tool("start_task", "把用户确认过的任务开始执行：只有用户确认了你列出的任务参数表后才能调用，绝不跳过确认。不占用聊天，结束后你的后台会通知用户。",
                props(req("title", "string", "任务标题"),
                        req("brief", "string", "任务说明，要写全：目标、资料（路径或 Files 文件 id，执行者用 file_pull 取）、交付标准"),
                        req("kind", "string", kinds.description()),
                        opt("work_type", "string", com.superagent.task.TaskKinds.WORK_TYPE_DESCRIPTION),
                        opt("member_id", "string", "交给哪位现有成员（用 list_team 查），他的人设和技能会带上；没有合适的就不填，直接作为独立任务执行"),
                        opt("repo", "string", "编码任务的代码位置：coding_targets 列出的仓库（本地路径或 https 地址）；交给项目的主 Agent 时只能用本项目登记的仓库，项目只有一个仓库可以不填"),
                        opt("branch", "string", "编码任务从哪个分支开始；不填就用本地仓库当前所在的分支（远程仓库用默认分支）。只有用户明确说了从哪个分支开始时才填，不要沿用记忆或以前任务里的分支"),
                        opt("delivery", "string", "编码任务的交付方式：merge 或 pr；不填用默认方式"),
                        opt("after", "string", com.superagent.task.TaskWaits.DESCRIPTION),
                        opt("run_on", "string", "在哪跑：cloud（云端）或 my_computer（用户自己的电脑，要公司已开启、用户已接入电脑）；用户没提就省略，按用户对这个成员的设置")),
                "title", "brief", "kind"),
                tool("coding_targets", "列出编码任务可以用的代码位置：本项目的仓库（交给项目的主 Agent 时）、允许的本地目录和仓库、最近用过的、已授权的平台。"
                                + "列编码任务的参数表之前调用。",
                        props(opt("member_id", "string", "打算交给哪位成员；不填则是独立任务")), (String[]) null));
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        String user = requireOwner(grant, "任务");
        if (superAgent.isBackground(grant) || grant.sessionId() == null) {
            throw new McpToolException("开始任务只能在和用户的聊天里进行");
        }
        if ("coding_targets".equals(name)) {
            try {
                return McpToolResult.ok(superAgent.codingTargets(user, strOrNull(args, "member_id")));
            } catch (IllegalArgumentException | NotFoundException e) {
                throw new McpToolException(e.getMessage());
            }
        }
        if (!"start_task".equals(name)) {
            throw new McpToolException("Unknown tool: " + name);
        }
        String kind = kinds.require(args);
        try {
            return McpToolResult.ok("任务已开始（id " + superAgent.startTask(user, strOrNull(args, "member_id"),
                    require(args, "title"), require(args, "brief"), grant.messageId(), kinds.require(args),
                    com.superagent.task.TaskWaits.parse(args), com.superagent.task.TaskKinds.genre(args), CodeSpec.of(args))
                    + "）。聊天里会自动出现任务卡片（任务名和执行成员，可点击跳转）；用一两句话告诉用户开始了，提到任务名和交给了谁，然后结束这一轮，不要等它做完。");
        } catch (IllegalArgumentException | NotFoundException e) {
            throw new McpToolException(e.getMessage() + (kinds.codes(kind) ? CodeSpec.NOT_AS_GENERAL : ""));
        }
    }
}
