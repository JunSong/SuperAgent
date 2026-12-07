package com.superagent.plugin.coding;

import com.superagent.core.project.ProjectRepo;
import com.superagent.core.task.Task;
import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.plugin.api.PlatformServices;
import com.superagent.runtime.mcp.McpGrants;
import com.superagent.runtime.mcp.McpToolException;
import com.superagent.runtime.mcp.McpToolProvider;
import com.superagent.runtime.mcp.McpToolResult;
import com.superagent.runtime.workspace.Workspaces;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.superagent.runtime.mcp.McpTools.props;
import static com.superagent.runtime.mcp.McpTools.tool;

/**
 * Where a person's coding tasks can work, for the agent filling in a coding task's confirm table: the project's
 * repositories, the admin's directories and the repositories under them, what the person used lately, which code
 * hosts they authorized.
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
                    sb.append("当前分支 ").append(currentBranch(r.location()));
                }
                sb.append("，交付方式 ").append(r.delivery()).append("）")
                        .append(r.purpose() == null ? "" : " 用途：" + r.purpose()).append("\n");
            });
        }
        List<Path> roots = platform.localRoots();
        if (roots.isEmpty()) {
            sb.append("本地代码目录：管理员没有开放（只能用远程 git 仓库地址；要用本地仓库请管理员在「系统设置 → 任务」里加目录）\n");
        } else {
            sb.append("允许的本地代码目录：").append(roots.stream().map(Path::toString).collect(Collectors.joining("、"))).append("\n");
            List<String> repos = new ArrayList<>();
            roots.forEach(root -> gitReposUnder(root, 2, repos));
            sb.append("其中的 git 仓库：").append(repos.isEmpty() ? "没找到" : String.join("、", repos)).append("\n");
        }
        List<String> recent = platform.tasksOf(owner, "coding").stream().map(Task::repo).filter(Objects::nonNull)
                .distinct().limit(5).toList();
        sb.append("最近用过的代码位置：").append(recent.isEmpty() ? "无" : String.join("、", recent)).append("\n");
        boolean github = platform.connectorToken("github", owner).isPresent();
        String gitlab = platform.connectorSite("gitlab", owner).orElse(null);
        sb.append("已授权：GitHub ").append(github ? "是" : "否（远程仓库开 PR 需要先在「连接」页授权）")
                .append("；GitLab ").append(gitlab != null ? "是（" + gitlab + "）" : "否").append("\n");
        return sb.toString();
    }

    /** The branch a local repository is checked out on now; what a task starts from unless the user names another. */
    private static String currentBranch(String location) {
        try {
            Path dir = Path.of(location);
            // Looked at as the machine sees it, like every other path here: the platform's own look.
            if (Workspaces.files().stat(WorkspaceRef.machine(), dir.resolve(".git").toString()).isPresent()) {
                String branch = new Git(java.util.Map.of()).text(dir, "rev-parse", "--abbrev-ref", "HEAD");
                if (!branch.isBlank() && !"HEAD".equals(branch)) {
                    return branch;
                }
            }
        } catch (IOException | RuntimeException e) {
            // not a repository this machine can read: fall back to the registered default
        }
        return "当前分支";
    }

    /** The admin's code directories, looked at as the machine sees them (links followed): the platform's own look. */
    private static void gitReposUnder(Path dir, int depth, List<String> out) {
        WorkspaceFiles files = Workspaces.files();
        WorkspaceRef machine = WorkspaceRef.machine();
        try {
            if (out.size() >= 15 || !files.stat(machine, dir.toString()).map(WorkspaceFiles.Entry::directory).orElse(false)) {
                return;
            }
            if (files.stat(machine, dir.resolve(".git").toString()).isPresent()) {
                out.add(dir.toString());
                return;
            }
            if (depth == 0) {
                return;
            }
            for (String kid : files.list(machine, dir.toString())) {
                Path p = dir.resolve(kid);
                if (!kid.startsWith(".") && files.stat(machine, p.toString()).map(WorkspaceFiles.Entry::directory).orElse(false)) {
                    gitReposUnder(p, depth - 1, out);
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            // an unreadable directory has no repositories to offer
        }
    }
}
