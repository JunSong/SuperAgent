package com.superagent.orchestrator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.agent.AgentGroupService;
import com.superagent.agent.AgentService;
import com.superagent.api.skill.SkillDto;
import com.superagent.api.task.CreateTaskRequest;
import com.superagent.api.task.TaskDto;
import com.superagent.core.agent.Agent;
import com.superagent.core.link.UnreadableMaterialsException;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.runtime.mcp.McpToolProvider;
import com.superagent.runtime.mcp.McpToolResult;
import com.superagent.skills.SkillService;
import com.superagent.task.TaskKinds;
import com.superagent.task.TaskNotFoundException;
import com.superagent.task.TaskService;
import com.superagent.task.TaskWaits;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.superagent.runtime.mcp.McpTools.opt;
import static com.superagent.runtime.mcp.McpTools.props;
import static com.superagent.runtime.mcp.McpTools.req;
import static com.superagent.runtime.mcp.McpTools.require;
import static com.superagent.runtime.mcp.McpTools.requireOwner;
import static com.superagent.runtime.mcp.McpTools.strOrNull;
import static com.superagent.runtime.mcp.McpTools.tool;

/**
 * Agents handing work to one another: in a chat, an agent sees the definitions of the speaker's own agents (never
 * anyone else's) and, once the speaker confirms, hands a piece of work to the one that fits as a task. There is no
 * chain of command: the doer runs it with its own character and memory, and the result comes back to this chat.
 * Chats only, so a handed-off task can't hand itself on again.
 */
@Component
public class AgentHandoffMcpTools implements McpToolProvider {

    private final AgentService agents;
    private final TaskService tasks;
    private final SkillService skills;
    private final AgentGroupService groups;

    private final TaskKinds kinds;

    public AgentHandoffMcpTools(AgentService agents, TaskService tasks, SkillService skills, AgentGroupService groups) {
        this(agents, tasks, skills, groups, TaskKinds.core());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentHandoffMcpTools(AgentService agents, TaskService tasks, SkillService skills, AgentGroupService groups,
                                TaskKinds kinds) {
        this.kinds = kinds;
        this.agents = agents;
        this.tasks = tasks;
        this.skills = skills;
        this.groups = groups;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.CHAT);
    }

    @Override
    public List<ObjectNode> tools() {
        return List.of(
                tool("agent_list", "列出正在和你说话的这个人自己的其他 Agent：id、名称、分组、人设、技能。"
                        + "一件事更适合别的 Agent 做时，先用它找到最合适的那个。只能看到这个人自己的 Agent。", props(), (String[]) null),
                // "确认交给它吗？" stays word for word: the chat page turns a closing question into a confirm button.
                tool("agent_handoff", "把一件事作为任务交给这个人自己的另一个 Agent 去做：它带着自己的人设、记忆和技能执行，"
                                + "结果会自动发回这个对话。先按任务参数表列出要做的事，多加一行「交给：〈Agent 名称〉」，"
                                + "问用户「确认交给它吗？」，用户确认后才调用；不要交给你自己。",
                        props(req("agent_id", "string", "接手的 Agent id（用 agent_list 查）"),
                                req("title", "string", "任务标题"), req("brief", "string", "任务说明：目标、范围、验收标准，写清楚接手的 Agent 需要知道的背景"),
                                req("kind", "string", kinds.description()),
                                opt("work_type", "string", TaskKinds.WORK_TYPE_DESCRIPTION),
                                opt("repo", "string", "在代码仓库里做的任务（如编码）的代码位置：本地仓库路径或 git 仓库地址（https://…）"),
                                opt("branch", "string", "从哪个分支开始；不填就用本地仓库当前所在的分支（远程仓库用默认分支），只有用户明确说了才填"),
                                opt("delivery", "string", "在代码仓库里做的任务的交付方式：merge 或 pr"),
                                opt("after", "string", TaskWaits.DESCRIPTION),
                                opt("requirement", "string", "任务关联的需求编号，如 #12；无关联时省略"),
                                opt("requirement_scope", "string", "关联公司需求池填 pool；省略时沿用任务所属项目，无项目时用需求池"),
                                opt("run_on", "string", "在哪跑：cloud（云端）或 my_computer（用户自己的电脑，要公司已开启、用户已接入电脑）；用户没提就省略，按用户对这个 Agent 的设置"),
                                opt("materials", "string", "要读的外部资料链接，多个用换行分开")),
                        "agent_id", "title", "brief", "kind"));
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        String user = requireOwner(grant, "交给别的 Agent");
        if (grant.kind() != McpGrants.Kind.CHAT || grant.agentId() == null || grant.sessionId() == null) {
            throw new McpToolException("只能在和某个 Agent 的对话里把事情交给别的 Agent");
        }
        return McpToolResult.ok(switch (name) {
            case "agent_list" -> list(user, grant.agentId());
            case "agent_handoff" -> handOff(user, grant, args);
            default -> throw new McpToolException("Unknown tool: " + name);
        });
    }

    private String list(String user, String self) {
        List<Agent> mine = agents.owned(user).stream().filter(a -> !a.isSuper() && !a.id().equals(self)).toList();
        if (mine.isEmpty()) {
            return "这个人除了你没有别的 Agent。需要的话可以用 agent_create 为他新建一个（先问他）。";
        }
        Map<String, String> skillNames = new HashMap<>();
        skills.list(user).forEach(s -> skillNames.put(s.id(), s.name()));
        Map<String, String> groupOf = groups.groupNames(user);
        StringBuilder sb = new StringBuilder("这个人的 Agent（" + mine.size() + " 个）：\n");
        for (Agent a : mine) {
            List<String> attached = skills.agentSkillIds(a.id()).stream().map(skillNames::get).filter(java.util.Objects::nonNull).toList();
            sb.append("- ").append(a.id()).append(" | ").append(a.name())
                    .append(groupOf.containsKey(a.id()) ? " | 分组 " + groupOf.get(a.id()) : "")
                    .append(attached.isEmpty() ? "" : " | 技能 " + String.join("、", attached))
                    .append("\n  人设：").append(a.persona() == null || a.persona().isBlank() ? "（未设置）" : oneLine(a.persona()))
                    .append("\n");
        }
        return sb.toString();
    }

    private String handOff(String user, McpGrants.Grant grant, JsonNode args) {
        String to = require(args, "agent_id");
        if (to.equals(grant.agentId())) {
            throw new McpToolException("不能交给你自己；自己做就用 create_task");
        }
        Agent doer = agents.owned(user).stream().filter(a -> a.id().equals(to) && !a.isSuper()).findFirst()
                .orElseThrow(() -> new McpToolException("没有这个 Agent，或它不是这个人自己的：用 agent_list 查可以交给谁"));
        String materials = strOrNull(args, "materials");
        TaskDto t;
        try {
            t = tasks.handOff(new CreateTaskRequest(require(args, "title"), require(args, "brief"), "web_chat",
                            strOrNull(args, "repo"), strOrNull(args, "branch"), null, null, null,
                            kinds.require(args), null, null, strOrNull(args, "delivery"), TaskWaits.parse(args),
                            TaskKinds.genre(args), strOrNull(args, "requirement"), null, strOrNull(args, "requirement_scope"),
                            strOrNull(args, "run_on")),
                    user, doer.id(), grant.agentId(), grant.sessionId(), grant.messageId(),
                    materials == null ? null : List.of(materials));
        } catch (UnreadableMaterialsException e) {
            throw new McpToolException(e.getMessage() + "\n把读不到的资料和原因照实告诉用户，处理好后再确认；不要说已经交出去了。");
        } catch (TaskNotFoundException | IllegalArgumentException e) {
            throw new McpToolException("没有交出去：" + e.getMessage() + "\n把原因告诉用户，改好参数表再确认；不要说已经交出去了。");
        }
        return "已交给「" + doer.name() + "」：任务 " + t.id() + "（" + t.title() + "），状态 " + t.status()
                + "。结果出来后会自动发到这个对话里。用一两句话告诉用户交给了谁、要做什么，然后结束这一轮。";
    }

    private static String oneLine(String s) {
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() > 160 ? t.substring(0, 160) + "…" : t;
    }
}
