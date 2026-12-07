package com.superagent.plugin.coding;


import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.runtime.workspace.Workspaces;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * After a restart, undoes a local delivery the old process left half done: a rebase stopped in the task's worktree,
 * or a squash-merge staged but not committed in the user's repository. Only what provably came from this task's
 * branch is undone (the delivery step then merges again); anything else is left alone and reported.
 */
final class MergeRecovery {

    private static final Pattern SQUASHED = Pattern.compile("(?m)^commit ([0-9a-f]{40})$");

    private final Git git;

    MergeRecovery(Git git) {
        this.git = git;
    }

    /** What was found that isn't this task's to undo, for the user (empty when there's nothing to say). */
    List<String> repair(CodingState s) {
        List<String> foreign = new ArrayList<>();
        if (!"local".equals(s.mode) || s.repoRoot == null || s.branch == null || s.deliveryResult != null) {
            return foreign;
        }
        synchronized (Workspace.repoLock(s.repoRoot)) {
            if (s.dir != null && directory(Path.of(s.dir))) {
                repairRebase(Path.of(s.dir), s, foreign);
            }
            Path root = Path.of(s.repoRoot);
            if (directory(root)) {
                repairMerge(root, s, foreign);
            }
        }
        return foreign;
    }

    private void repairRebase(Path dir, CodingState s, List<String> foreign) {
        for (String state : List.of("rebase-merge", "rebase-apply")) {
            Path headName = gitPath(dir, state).resolve("head-name");
            if (file(headName)) {
                String rebasing = read(headName);
                if (rebasing.equals("refs/heads/" + s.branch)) {
                    git.git(dir, "rebase", "--abort");
                } else {
                    foreign.add("任务工作目录 " + dir + " 停在变基一半（" + rebasing + "），不是这个任务的分支，没有动它。");
                }
                return;
            }
        }
    }

    private void repairMerge(Path root, CodingState s, List<String> foreign) {
        Path mergeHead = gitPath(root, "MERGE_HEAD");
        if (file(mergeHead)) {
            if (ours(root, read(mergeHead), s)) {
                git.git(root, "merge", "--abort");
            } else {
                foreign.add("你的仓库 " + root + " 正停在一次合并中间（不是这个任务做的），没有动它；请先完成或放弃那次合并。");
            }
            return;
        }
        Path squash = gitPath(root, "SQUASH_MSG");
        boolean staged = !git.git(root, "diff", "--cached", "--quiet").ok();
        if (!file(squash) || !staged) {
            return;
        }
        List<String> commits = new ArrayList<>();
        Matcher m = SQUASHED.matcher(read(squash));
        while (m.find()) {
            commits.add(m.group(1));
        }
        if (!commits.isEmpty() && commits.stream().allMatch(c -> ours(root, c, s))) {
            git.git(root, "reset", "--merge");
        } else {
            foreign.add("你的仓库 " + root + " 里有一次没提交的 squash 合并（不是这个任务做的），没有动它；"
                    + "请先提交或放弃它，再回复「继续」。");
        }
    }

    /** On the task's branch and not already on the branch it merges into: only this task made it. */
    private boolean ours(Path root, String sha, CodingState s) {
        return git.git(root, "merge-base", "--is-ancestor", sha, s.branch).ok()
                && (s.baseBranch == null || !git.git(root, "merge-base", "--is-ancestor", sha, s.baseBranch).ok());
    }

    private Path gitPath(Path dir, String name) {
        return dir.resolve(git.text(dir, "rev-parse", "--git-path", name));
    }

    // git's own state, where git keeps it (a worktree's is in its repository): the platform's look, not the agent's.

    private static java.util.Optional<WorkspaceFiles.Entry> stat(Path p) {
        try {
            return Workspaces.files().stat(WorkspaceRef.machine(), p.toAbsolutePath().toString());
        } catch (IOException | IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
    }

    private static boolean directory(Path p) {
        return stat(p).map(WorkspaceFiles.Entry::directory).orElse(false);
    }

    private static boolean file(Path p) {
        return stat(p).map(e -> !e.directory()).orElse(false);
    }

    private static String read(Path file) {
        try {
            return new String(Workspaces.files().read(WorkspaceRef.machine(), file.toAbsolutePath().toString()),
                    java.nio.charset.StandardCharsets.UTF_8).strip();
        } catch (IOException | IllegalArgumentException e) {
            return "";
        }
    }
}
