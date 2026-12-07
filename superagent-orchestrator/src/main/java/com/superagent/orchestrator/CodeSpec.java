package com.superagent.orchestrator;

import com.fasterxml.jackson.databind.JsonNode;
import com.superagent.core.project.ProjectAccess;
import com.superagent.core.project.ProjectRepo;
import com.superagent.core.task.TaskKind;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Where a task the SuperAgent hands out works: its repository, the branch it starts from, how it is delivered, and the
 * machine it runs on ({@code cloud} or {@code my_computer}), each null when not said.
 */
record CodeSpec(String repo, String branch, String delivery, String runOn) {

    static final CodeSpec NONE = new CodeSpec(null, null, null, null);

    CodeSpec(String repo, String branch, String delivery) {
        this(repo, branch, delivery, null);
    }

    /** Told with a coding task that couldn't be made: a general one would change code with no checks at all. */
    static final String NOT_AS_GENERAL = "\n任务没有创建。把原因和办法照实告诉用户，改好参数表再请他确认；不要改成普通任务来绕过。";

    static CodeSpec of(JsonNode args) {
        return new CodeSpec(text(args, "repo"), text(args, "branch"), text(args, "delivery"), text(args, "run_on"));
    }

    /**
     * What a task for {@code memberId} (null: no member) runs on. A project's lead works only on the repositories
     * registered in its project, and takes nothing once the project is archived: checked here, as a prompt alone
     * wouldn't hold. With one repository it needn't be named; its branch and delivery are the defaults.
     */
    static CodeSpec forMember(ProjectAccess projects, String owner, String memberId, String kind,
                              java.util.function.Predicate<String> codes, CodeSpec asked) {
        boolean coding = codes.test(kind);
        CodeSpec code = coding ? asked
                : TaskKind.fromStorage(kind) == TaskKind.WORKTYPE ? new CodeSpec(asked.repo, null, null, asked.runOn) // only read there
                : new CodeSpec(null, null, null, asked.runOn);
        String project = projects == null || memberId == null ? null : projects.projectOfAgent(memberId).orElse(null);
        if (project == null) {
            return code;
        }
        if (!projects.member(project, owner)) {
            throw new IllegalArgumentException("用户不是这个项目的成员，不能把任务派给它的 Agent");
        }
        if (projects.projectArchived(project)) {
            throw new IllegalArgumentException("项目已归档，不能再派任务");
        }
        if (!coding && code.repo == null) {
            return code;
        }
        ProjectRepo repo = pick(projects.reposOfAgent(memberId), code.repo);
        // A local repository starts from the branch it has checked out right now (Workspace.resolve); only a remote
        // one falls back to the default branch registered for it.
        String branch = code.branch != null ? code.branch
                : repo.remote() ? repo.defaultBranch() : null;
        return coding ? new CodeSpec(repo.location(), branch,
                code.delivery != null ? code.delivery : repo.delivery(), code.runOn)
                : new CodeSpec(repo.location(), null, null, code.runOn);
    }

    private static ProjectRepo pick(List<ProjectRepo> repos, String asked) {
        if (repos.isEmpty()) {
            throw new IllegalArgumentException("这个项目还没有登记仓库：请项目负责人先在项目里添加仓库");
        }
        String listed = repos.stream().map(r -> r.name() + "（" + r.location() + "）").collect(Collectors.joining("、"));
        if (asked == null) {
            if (repos.size() > 1) {
                throw new IllegalArgumentException("这个项目有多个仓库，要说明用哪一个：" + listed);
            }
            return repos.get(0);
        }
        return repos.stream().filter(r -> asked.equals(r.name()) || bare(asked).equals(bare(r.location()))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("项目里没有登记这个仓库：" + asked
                        + "。派给项目 Agent 的任务只能用本项目的仓库：" + listed));
    }

    private static String bare(String location) {
        return location.strip().replaceAll("/+$", "").replaceAll("\\.git$", "");
    }

    private static String text(JsonNode args, String field) {
        String v = args.path(field).asText("").strip();
        return v.isEmpty() ? null : v;
    }
}
