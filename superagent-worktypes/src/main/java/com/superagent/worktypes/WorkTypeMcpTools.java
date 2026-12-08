package com.superagent.worktypes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.superagent.api.worktype.WorkTypeDto;
import com.superagent.core.error.ForbiddenException;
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
 * Work types in a chat: see which there are and what each does, and make or change one with the user (there is no
 * editing page: people tell the agent what they want, the agent writes it). Saving is for after the user agreed.
 */
@Component
public class WorkTypeMcpTools implements McpToolProvider {

    /** The format, for the agent writing one. */
    static final String FORMAT = """
            工作类型的写法：开头一段用 --- 包起来的 YAML 配置，后面是给模型看的说明。
            ---
            worktype: 一个英文标识，如 tech-design
            deliverable: 交付什么（一句话）
            deliverables: [md, png]        # 必须交付的文件类型；只回复文字就不写
            repo: required                 # 要读代码仓库时写 required（任务必须给仓库路径）或 optional；不读就不写
            acceptance:                    # 最后检查用的验收标准，一行一条，要能核对
              - ……
            steps:
              - key: goal                  # 小写英文
                name: 确定目标              # 显示给人看的名字
                do: confirm                # confirm 整理后请用户确认 | work 做一部分工作 | write 写交付物（平台核对）| review 换模型按验收标准检查 | deliver 交付
                standards: [规范名]         # 这一步要遵循的 skill（规范），可省略
                done: 怎么算做完（一句话）
                sections: [概述, [背景, 现状]]  # 只有 write 步骤能写：文档必须有的小节，[甲, 乙] 表示标题含其中之一即可
                checks: [links]            # 只有 write 步骤能写：平台对文档做的检查，可选的见下面「可用的检查」
                evidence: true             # 只有 work 步骤能写：这一步交证据日志（notes_submit 交「证据」笔记），后面核对数字和证据编号用
                reviewers: [editor]        # 只有 review 步骤能写：从哪几个角度评审，各开一个新会话；可选的见下面「可用的评审角度」
            ---
            ## 这类工作是什么
            一段话说清楚这类工作做什么、做给谁。
            ## 确定目标                     # 每一步一节，标题和 name 完全一样
            这一步具体怎么做……
            """;

    private final WorkTypeService workTypes;

    /** The format, with the checks and review perspectives the installed plugins offer. */
    String format() {
        StringBuilder sb = new StringBuilder(FORMAT).append("\n可用的检查：");
        workTypes.checkNames().forEach((name, what) -> sb.append(name).append("（").append(what).append("）、"));
        sb.append("\n可用的评审角度：");
        workTypes.reviewerList().forEach(r -> sb.append(r.name()).append("（").append(r.label()).append("）、"));
        return sb.append("\n").toString();
    }

    public WorkTypeMcpTools(WorkTypeService workTypes) {
        this.workTypes = workTypes;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.CHAT, McpGrants.Kind.SUPER);
    }

    @Override
    public List<ObjectNode> tools() {
        return List.of(
                tool("worktype_list", "列出用户能用的工作类型（内置的、公司的、自己的）：名字、适合做什么、有哪几步。"
                        + "列任务参数表之前先看一下：要做的事和某个工作类型对得上，就按它建任务（kind=worktype，work_type 填它的名字）。",
                        props(), (String[]) null),
                tool("worktype_get", "查看一个工作类型的全文：每一步做什么、遵循哪些规范、怎么算做完，以及验收标准。修改工作类型前先读全文。",
                        props(req("name", "string", "工作类型的名字")), "name"),
                tool("worktype_save", "新建或修改一个工作类型（同一层里同名就是修改）。只能在用户看过你写的草稿、明确同意之后调用。"
                        + "适合的时机：和用户一起完成了一件事，过程里用户提了不少要求和修改，以后还会做同类的事——这时主动问一句"
                        + "「要不要把这次的做法存成一个工作类型？」，用户同意后，把这次走过的步骤和用户的要求整理成草稿给他看。\n" + format(),
                        props(req("name", "string", "工作类型的名字，如「写技术方案」「做竞品分析」"),
                                req("description", "string", "一句话：适合做什么、有哪几步"),
                                req("content", "string", "完整的工作类型文本（配置 + 每一步的说明），格式见上"),
                                opt("space", "string", "personal（默认，只有自己能用）或 company（全公司都能用，只有管理员能存）")),
                        "name", "description", "content"));
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        String owner = requireOwner(grant, "工作类型");
        if (grant.kind() == McpGrants.Kind.SUPER && grant.sessionId() == null) {
            // A background round reads other people's messages: it never changes what the company works by.
            throw new McpToolException("后台处理不能查看或修改工作类型，只能在和用户的聊天里进行");
        }
        try {
            String text = switch (name) {
                case "worktype_list" -> list(owner);
                case "worktype_get" -> get(require(args, "name"), owner);
                case "worktype_save" -> {
                    WorkTypeDto w = workTypes.save(require(args, "name"), strOrNull(args, "description"),
                            args.path("content").asText(""), strOrNull(args, "space"), owner);
                    yield "已保存工作类型「" + w.name() + "」（" + ("company".equals(w.space()) ? "公司" : "个人") + "，"
                            + w.steps().size() + " 步）。用户可以在「工作类型」页看到它；以后同类的任务按 kind=worktype、work_type=「"
                            + w.name() + "」创建。";
                }
                default -> throw new McpToolException("Unknown tool: " + name);
            };
            return McpToolResult.ok(text);
        } catch (IllegalArgumentException | ForbiddenException | NotFoundException e) {
            throw new McpToolException(e.getMessage());
        }
    }

    private String list(String owner) {
        List<WorkTypeDto> all = workTypes.list(owner);
        if (all.isEmpty()) {
            return "还没有工作类型。";
        }
        StringBuilder sb = new StringBuilder("共 " + all.size() + " 个工作类型：\n");
        for (WorkTypeDto w : all) {
            sb.append("- ").append(w.name()).append(w.builtIn() ? "（内置）" : "company".equals(w.space()) ? "（公司）" : "（个人）")
                    .append(w.enabled() ? "" : "（已停用）").append("：").append(w.description() == null ? "" : w.description());
            if (w.error() != null) {
                sb.append(" ⚠️ ").append(w.error());
            } else {
                sb.append(" 步骤：").append(String.join(" → ", w.steps().stream().map(WorkTypeDto.Step::name).toList()));
                if (!"none".equals(w.repo())) {
                    sb.append("（要读代码：").append("required".equals(w.repo()) ? "必须" : "可选").append("给本地仓库路径 repo）");
                }
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private String get(String name, String owner) {
        WorkTypeDto w = workTypes.list(owner).stream().filter(x -> x.name().equalsIgnoreCase(name.strip())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("没有叫「" + name + "」的工作类型（用 worktype_list 看有哪些）"));
        return "工作类型「" + w.name() + "」" + (w.builtIn() ? "（内置）" : "") + (w.canWrite() ? "" : "（你只能看，不能改）")
                + (w.error() == null ? "" : "\n⚠️ " + w.error()) + "\n\n" + w.content();
    }
}
