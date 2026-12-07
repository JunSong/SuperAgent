package com.superagent.plugin.coding;

import com.superagent.core.project.ProjectRepo;
import com.superagent.core.task.Task;
import com.superagent.plugin.api.PlatformServices;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.runtime.mcp.McpToolProvider;
import com.superagent.runtime.mcp.McpToolResult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.superagent.runtime.mcp.McpTools.props;
import static com.superagent.runtime.mcp.McpTools.tool;

/**
 * Where a person's coding tasks can work, for the agent filling in a coding task's confirm table: the project's
 * repositories, what the person used lately, which code hosts they authorized.
 */
@Component
public class CodingTargetsMcpTools implements McpToolProvider {

    static final List<String> TOOLS = List.of("mcp__superagent__coding_targets");

    private final PlatformServices platform;

    public CodingTargetsMcpTools(PlatformServices platform) {
        this.platform = platform;
    }

    @Override
    public Set<McpGrants.Kind> kinds() {
        return Set.of(McpGrants.Kind.CHAT);
    }

    @Override
    public List<ObjectNode> tools() {
        return List.of(tool("coding_targets", "编码任务能在哪里做：你所在项目配置的仓库（优先用）、允许的本地代码目录和其中的 git 仓库、"
                + "用户最近用过的代码位置、是否授权了 GitHub/GitLab。列编码任务的参数表之前先调用，用它填「代码位置」并给出可选项。",
                props(), (String[]) null));
    }

    @Override
    public McpToolResult call(McpGrants.Grant grant, String name, JsonNode args) {
        if (!"coding_targets".equals(name)) {
            throw new McpToolException("Unknown tool: " + name);
        }
        return McpToolResult.ok(targets(grant.owner(), grant.agentId()));
    }

    String targets(String owner, String agentId) {
        StringBuilder sb = new StringBuilder();
        List<ProjectRepo> projectRepos = agentId == null ? List.of() : platform.projectRepos(agentId);
        if (!projectRepos.isEmpty()) {
            sb.append("本项目的仓库（项目内的编码任务优先用这些；一个任务只改一个仓库，要改多个仓库就每个仓库建一个子任务）：\n");
            projectRepos.forEach(r -> {
                sb.append("- ").append(r.name()).append("：").append(r.location()).append("（");
                if (r.remote()) {
                    sb.append("默认分支 ").append(r.defaultBranch() == null ? "仓库默认" : r.defaultBranch());
                } else {
                    // On the person's own computer, which the platform doesn't look into: a task starts from what is checked out.
                    sb.append("从它当前检出的分支开始");
                }
                sb.append("，交付方式 ").append(r.delivery()).append("）")
                        .append(r.purpose() == null ? "" : " 用途：" + r.purpose()).append("\n");
            });
        }
        sb.append("代码位置用 git 仓库地址（https://…）；本机仓库要等「我的电脑」上线后才能用\n");
        List<String> recent = platform.tasksOf(owner, "coding").stream().map(Task::repo).filter(Objects::nonNull)
                .distinct().limit(5).toList();
        sb.append("最近用过的代码位置：").append(recent.isEmpty() ? "无" : String.join("、", recent)).append("\n");
        boolean github = platform.connectorToken("github", owner).isPresent();
        String gitlab = platform.connectorSite("gitlab", owner).orElse(null);
        sb.append("已授权：GitHub ").append(github ? "是" : "否（远程仓库开 PR 需要先在「连接」页授权）")
                .append("；GitLab ").append(gitlab != null ? "是（" + gitlab + "）" : "否").append("\n");
        return sb.toString();
    }
}
