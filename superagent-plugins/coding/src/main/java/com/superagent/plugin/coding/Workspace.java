package com.superagent.plugin.coding;


import com.superagent.core.workspace.WorkspaceFiles;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.runtime.workspace.Workspaces;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where a coding task's changes are made and how they leave: a worktree off a local repository (squash-merged back
 * into the branch it started from), or a fresh clone of a remote one (pushed to a new branch). Every task gets its
 * own; nothing is shared with another task.
 */
final class Workspace {

    static final String AGENT_NAME = "SuperAgent";
    static final String AGENT_EMAIL = "agent@superagent.local";
    /** Where the platform keeps its files in a workspace (CLI sessions, installed skills): never the task's change. */
    static final String PLATFORM_DIR = ".superagent";
    /**
     * Committed before a rebase, which refuses a worktree with unstaged changes: work the agent left uncommitted, and
     * the platform's folder, whose tracked files a skill install deletes on every turn.
     */
    private static final String LEFTOVERS = "本任务还没提交的改动";

    /** One merge at a time into a local branch: the next task rebases onto what the last one merged. */
    private static final Map<String, Object> REPO_LOCKS = new ConcurrentHashMap<>();

    private final Git git;

    Workspace(Git git) {
        this.git = git;
    }

    static boolean isRemote(String repo) {
        String r = repo == null ? "" : repo.strip();
        return r.matches("(?i)(https?|ssh|git)://.+") || r.matches("[\\w.-]+@[\\w.-]+:.+");
    }

    // --- intake ---

    /** Checks the repository and pins what the task starts from; a problem is said plainly, for the user to fix. */
    void resolve(CodingState s, String branch, List<Path> roots) {
        if (s.mode.equals("local")) {
            if (roots.isEmpty()) {
                throw new IllegalArgumentException("这家公司还没开放本地代码目录：请管理员在「系统设置 → 编码任务」里加上允许的目录，"
                        + "或者改用远程仓库地址");
            }
            String where = s.machine == null ? "这台服务器" : "Worker";
            Path given = Machines.on(s.machine, s.repo);
            if (!Machines.absolute(s.repo) || !machineDirectory(given)) {
                throw new IllegalArgumentException("找不到代码目录 " + s.repo + "：请写" + where + "上的完整路径");
            }
            Path path = real(given);
            Git.Result top = git.git(path, "rev-parse", "--show-toplevel");
            if (!top.ok()) {
                throw new IllegalArgumentException(s.repo + " 不是 git 仓库：编码任务需要在 git 仓库里做（可以先 git init）");
            }
            Path repoRoot = real(Machines.there(path, top.out()));
            // Both the path and the repository it belongs to: a subdirectory of an allowed root can't sit in a repo above it.
            if (!under(path, roots) || !under(repoRoot, roots)) {
                throw new IllegalArgumentException(Machines.abs(repoRoot) + " 不在允许的代码目录里（" + roots.stream().map(Path::toString)
                        .collect(java.util.stream.Collectors.joining("、")) + "）：请管理员在「系统设置 → 编码任务」里加上");
            }
            s.repoRoot = repoRoot.toString();
            Path root = Path.of(s.repoRoot);
            String current = git.text(root, "rev-parse", "--abbrev-ref", "HEAD");
            s.baseBranch = branch != null ? branch : current;
            if ("HEAD".equals(s.baseBranch)) {
                throw new IllegalArgumentException("仓库当前不在任何分支上（detached HEAD）：请先切到要合并回去的分支");
            }
            Git.Result sha = git.git(root, "rev-parse", "--verify", s.baseBranch + "^{commit}");
            if (!sha.ok()) {
                throw new IllegalArgumentException("仓库里没有分支 " + s.baseBranch);
            }
            s.baseSha = sha.out().strip();
        } else {
            s.baseBranch = branch; // a clone of the default branch tells which it is
        }
    }

    /** {@code p} as it really is on its machine (links followed), still naming that machine. */
    private static Path real(Path p) {
        try {
            return Machines.there(p, files().realPath(Machines.machineOf(p), Machines.abs(p))
                    .orElseThrow(() -> new IllegalArgumentException("找不到代码目录 " + Machines.abs(p))));
        } catch (IOException e) {
            throw new IllegalArgumentException("找不到代码目录 " + Machines.abs(p));
        }
    }

    /** {@code p} (a real path) lies in one of {@code roots} (paths on its machine), each taken as it really is. */
    private static boolean under(Path p, List<Path> roots) {
        Path mine = Path.of(Machines.abs(p));
        return roots.stream().anyMatch(r -> {
            try {
                return files().realPath(Machines.machineOf(p), r.toString())
                        .map(real -> mine.startsWith(Path.of(Machines.slashes(real))))
                        .orElse(false); // a root that no longer exists allows nothing
            } catch (IOException | IllegalArgumentException e) {
                return false;
            }
        });
    }

    private static WorkspaceFiles files() {
        return Workspaces.files();
    }

    private static boolean machineDirectory(Path p) {
        try {
            return files().stat(Machines.machineOf(p), Machines.abs(p)).map(WorkspaceFiles.Entry::directory).orElse(false);
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    /** A path inside {@code dir} (a workspace the agent writes) that is a directory; links lead nowhere. */
    private static boolean directoryIn(Path dir, String path) {
        try {
            return files().stat(WorkspaceRef.of(dir.toString()), path).map(WorkspaceFiles.Entry::directory).orElse(false);
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    /** Uncommitted changes in the user's own checkout, which a later merge might run into (a warning, not a stop). */
    List<String> localChanges(CodingState s) {
        if (!"local".equals(s.mode)) {
            return List.of();
        }
        Git.Result r = git.git(Path.of(s.repoRoot), "status", "--porcelain");
        return r.ok() ? r.out().lines().filter(l -> !l.isBlank()).map(l -> l.substring(Math.min(3, l.length()))).toList()
                : List.of();
    }

    /** A remote is there and readable with these credentials (and has {@code branch}, when one is named). */
    void reachable(String repo, String branch, Map<String, String> auth) {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        Git.Result r = git.git(tmp, 30, auth, "ls-remote", "--heads", repo);
        if (!r.ok()) {
            // git's own words stay in the log: they can describe whatever the server reached.
            org.slf4j.LoggerFactory.getLogger(Workspace.class).info("ls-remote {} failed: {}", repo, Git.tail(r.output(), 500));
            throw new IllegalArgumentException("读不到仓库 " + repo + "：请确认地址对、仓库存在，并且你授权的账号有权限访问");
        }
        if (branch != null && r.out().lines().noneMatch(l -> l.endsWith("refs/heads/" + branch))) {
            throw new IllegalArgumentException("仓库 " + repo + " 里没有分支 " + branch);
        }
    }

    // --- provisioning ---

    /** Makes the task's own working copy on its own branch, and returns where it is. */
    Path provision(CodingState s, Path workRoot, String taskId, Map<String, String> auth) throws IOException {
        Path dir = workRoot.resolve("code").resolve(taskId);
        files().mkdirs(WorkspaceRef.of(workRoot.toString()), "code");
        s.branch = "agent/" + taskId.substring(0, Math.min(8, taskId.length()));
        if (s.mode.equals("local")) {
            Path root = Path.of(s.repoRoot);
            if (!directoryIn(workRoot, "code/" + taskId)) {
                Git.Result add = git.git(root, "worktree", "add", "-B", s.branch, Machines.abs(dir), s.baseSha);
                if (!add.ok()) {
                    throw new Git.GitException("worktree add", add.output());
                }
            }
        } else {
            if (!directoryIn(dir, ".git")) {
                List<String> args = new ArrayList<>(List.of("clone", "--filter=blob:none"));
                if (s.baseBranch != null) {
                    args.addAll(List.of("--branch", s.baseBranch));
                }
                args.addAll(List.of(s.repo, Machines.abs(dir)));
                Git.Result clone = git.git(dir.getParent(), 1800, auth, args.toArray(String[]::new));
                if (!clone.ok()) {
                    throw new Git.GitException("clone", clone.output());
                }
            }
            s.baseBranch = s.baseBranch != null ? s.baseBranch : git.text(dir, "rev-parse", "--abbrev-ref", "HEAD");
            if (s.pushed && s.baseSha != null) {
                // On another machine now (v0.4 §8): carry on from the branch as last pushed, on the base it started from.
                Git.Result fetch = git.git(dir, 600, auth, "fetch", "origin",
                        "+refs/heads/" + s.branch + ":refs/remotes/origin/" + s.branch);
                if (!fetch.ok()) {
                    throw new Git.GitException("fetch", fetch.output());
                }
                git.text(dir, "checkout", "-B", s.branch, "refs/remotes/origin/" + s.branch);
            } else {
                s.baseSha = git.text(dir, "rev-parse", "HEAD");
                git.text(dir, "checkout", "-B", s.branch);
            }
        }
        s.dir = dir.toString();
        return dir;
    }

    // --- what the checks leave behind ---

    /** The untracked files git doesn't ignore, each by its path. */
    Set<String> untracked(CodingState s) {
        Git.Result r = git.git(Path.of(s.dir), "ls-files", "--others", "--exclude-standard");
        return r.ok() ? new java.util.HashSet<>(r.out().lines().filter(l -> !l.isBlank()).toList()) : Set.of();
    }

    /**
     * Records what appeared since {@code before} (the untracked files when the checks started) as their output: a
     * directory that's entirely new as one entry ({@code __pycache__/}), else each new file in it.
     */
    void noteGenerated(CodingState s, Set<String> before) {
        Path dir = Path.of(s.dir);
        Git.Result r = git.git(dir, "ls-files", "--others", "--exclude-standard", "--directory");
        if (!r.ok()) {
            return;
        }
        java.util.LinkedHashSet<String> found = new java.util.LinkedHashSet<>(s.generated);
        for (String entry : r.out().lines().filter(l -> !l.isBlank()).toList()) {
            if (entry.startsWith(PLATFORM_DIR + "/") || entry.equals(PLATFORM_DIR + "/")) {
                continue;
            }
            if (!entry.endsWith("/")) {
                if (!before.contains(entry)) {
                    found.add(entry);
                }
            } else if (before.stream().noneMatch(b -> b.startsWith(entry))) {
                found.add(entry);
            } else { // a directory the work already had untracked files in: only the new ones
                git.git(dir, "ls-files", "--others", "--exclude-standard", "--", entry).out().lines()
                        .filter(f -> !f.isBlank() && !before.contains(f)).forEach(found::add);
            }
        }
        s.generated = new ArrayList<>(found);
    }

    // --- recording the work ---

    /**
     * Commits whatever the agent left uncommitted, so the branch holds all of it; false when there was nothing.
     * The platform's own folder is never part of it (see {@link #keepPlatformFolderAsBase}).
     */
    boolean commitAll(CodingState s, String message) {
        Path dir = Path.of(s.dir);
        stageAll(dir, s.generated);
        keepPlatformFolderAsBase(dir, s.baseSha);
        // Against the task's start, not HEAD: also takes back caches the agent committed itself.
        unstageCaches(dir, s.baseSha);
        if (git.git(dir, "diff", "--cached", "--quiet").ok()) {
            return false;
        }
        git.text(dir, "-c", "user.name=" + AGENT_NAME, "-c", "user.email=" + AGENT_EMAIL, "commit", "-q", "-m", message);
        return true;
    }

    /**
     * The platform writes into {@code .superagent/} while a task runs: CLI session files, and the run's skills, whose
     * install replaces the folder and so deletes any file the repository tracks there. A {@code .gitignore} keeps new
     * files out but not those deletions, and the agent may have committed either itself. So the index gets that
     * folder back exactly as the base had it, and the next commit takes back whatever earlier commits did there.
     * The files on disk stay (the CLIs need them); tracked ones are written back, so the worktree stays clean for a
     * rebase.
     */
    /**
     * Stages everything but the platform's folder, and leaves it as the last commit has it. Not with an
     * {@code :(exclude)} pathspec: when the repository's {@code .gitignore} lists that folder, git refuses the pathspec
     * as naming an ignored path and fails the add. The tracked files under it are restored in the worktree too: a skill
     * install deletes them every turn, and {@code git rebase --continue} refuses while the worktree has anything
     * unstaged (with a message about merge conflicts, which is misleading).
     */
    private void stageAll(Path dir, List<String> generated) {
        git.text(dir, "add", "-A");
        // What the checks produced stays in the worktree (the next run may use it) but out of the commit.
        for (int i = 0; i < generated.size(); i += 100) {
            List<String> args = new ArrayList<>(List.of("reset", "-q", "HEAD", "--"));
            args.addAll(generated.subList(i, Math.min(generated.size(), i + 100)));
            git.git(dir, args.toArray(String[]::new)); // a path that's gone since matches nothing: fine
        }
        git.text(dir, "reset", "-q", "HEAD", "--", PLATFORM_DIR);
        if (!git.text(dir, "ls-files", "--", PLATFORM_DIR).isEmpty()) {
            git.text(dir, "checkout", "--", PLATFORM_DIR);
        }
    }

    /**
     * Takes out of the index the cache files ({@link CacheFiles}) added since {@code since}; they stay on disk. Only
     * added ones: a file the repository already tracked is the user's business.
     */
    private void unstageCaches(Path dir, String since) {
        Git.Result r = git.git(dir, "diff", "--cached", "--name-only", "--diff-filter=A", "-z", since);
        if (!r.ok()) {
            return;
        }
        List<String> caches = java.util.Arrays.stream(r.out().split("\0")).filter(p -> !p.isBlank() && CacheFiles.is(p)).toList();
        for (int i = 0; i < caches.size(); i += 100) {
            List<String> args = new ArrayList<>(List.of("rm", "-q", "--cached", "--ignore-unmatch", "--"));
            args.addAll(caches.subList(i, Math.min(caches.size(), i + 100)));
            git.text(dir, args.toArray(String[]::new));
        }
    }

    private void keepPlatformFolderAsBase(Path dir, String base) {
        git.text(dir, "reset", "-q", base, "--", PLATFORM_DIR);
        if (!git.text(dir, "ls-files", "--", PLATFORM_DIR).isEmpty()) {
            git.text(dir, "checkout", "--", PLATFORM_DIR);
        }
    }

    /** The files changed since the task started, with their line counts, and each one's diff (capped). */
    void recordChanges(CodingState s) {
        Path dir = Path.of(s.dir);
        // One call for the counts and the patches: the patches come in the same order as the counts, one
        // "diff --git" section per file (a rename too, which a per-path diff of "old => new" would miss).
        String out = git.text(dir, "diff", "--numstat", "-p", s.baseSha + "..HEAD");
        int patchesAt = out.indexOf("\ndiff --git ");
        String counts = patchesAt < 0 ? out : out.substring(0, patchesAt);
        List<CodingState.ChangedFile> files = new ArrayList<>();
        for (String line : counts.lines().toList()) {
            String[] p = line.split("\t", 3);
            if (p.length == 3) {
                files.add(new CodingState.ChangedFile(p[2], num(p[0]), num(p[1])));
            }
        }
        List<String> patches = patchesAt < 0 ? List.of() : List.of(out.substring(patchesAt + 1).split("\n(?=diff --git )"));
        s.files = files;
        s.patches.clear();
        int budget = 400_000;
        for (int i = 0; i < files.size() && i < patches.size() && budget > 0; i++) {
            String patch = patches.get(i).endsWith("\n") ? patches.get(i) : patches.get(i) + "\n";
            String kept = patch.length() > 40_000 ? patch.substring(0, 40_000) + "\n…（太长，只显示开头）" : patch;
            s.patches.put(files.get(i).path(), kept);
            budget -= kept.length();
        }
    }

    /**
     * The worktree as it stands: HEAD and what {@code git status} lists (the CLIs' own session files aside), from one
     * {@code status --porcelain=v2 --branch}, which carries the HEAD commit along with the entries.
     */
    record Snapshot(String head, java.util.Set<String> status) {
    }

    Snapshot snapshot(CodingState s) {
        return snapshot(Path.of(s.dir));
    }

    private Snapshot snapshot(Path dir) {
        String head = null;
        java.util.Set<String> entries = new java.util.TreeSet<>();
        for (String line : git.text(dir, "status", "--porcelain=v2", "--branch", "--untracked-files=all").lines().toList()) {
            if (line.startsWith("# branch.oid ")) {
                head = line.substring("# branch.oid ".length()).strip();
            } else if (!line.startsWith("#") && !line.isBlank() && !entryPath(line).startsWith(PLATFORM_DIR + "/")) {
                entries.add(line);
            }
        }
        return new Snapshot(head, entries);
    }

    /** The path a porcelain v2 entry is about (for a rename, its new path). */
    static String entryPath(String line) {
        String path = switch (line.charAt(0)) {
            case '1' -> field(line, 8);
            case '2' -> field(line, 9);
            case 'u' -> field(line, 10);
            default -> line.length() > 2 ? line.substring(2) : ""; // "? path", "! path"
        };
        int tab = path.indexOf('\t'); // a rename: "new\told"
        return tab < 0 ? path : path.substring(0, tab);
    }

    private static String field(String line, int skip) {
        String[] p = line.split(" ", skip + 1);
        return p.length > skip ? p[skip] : "";
    }

    /**
     * Puts the worktree back as {@code before} had it (a reviewer only reads): its commits dropped, its edits undone,
     * the files it added deleted. False when it had changed nothing.
     */
    boolean restore(CodingState s, Snapshot before) {
        Path dir = Path.of(s.dir);
        if (snapshot(dir).equals(before)) {
            return false;
        }
        git.text(dir, "reset", "-q", "--hard", before.head());
        for (String line : snapshot(dir).status()) {
            if (line.startsWith("? ") && !before.status().contains(line)) {
                String added = entryPath(line);
                try {
                    files().delete(WorkspaceRef.of(dir.toString()), added);
                } catch (IllegalArgumentException e) {
                    // outside the worktree, or through a link: not the reviewer's file to remove
                } catch (IOException e) {
                    throw new IllegalStateException("could not undo the reviewer's file " + added + ": " + e.getMessage(), e);
                }
            }
        }
        return true;
    }

    /** The whole change, for the reviewer (capped). */
    String diff(CodingState s, int maxChars) {
        return diffSince(s, s.baseSha, maxChars);
    }

    /** What changed since {@code sha} (capped). */
    String diffSince(CodingState s, String sha, int maxChars) {
        String d = git.git(Path.of(s.dir), "diff", sha + "..HEAD").out();
        return d.length() <= maxChars ? d : d.substring(0, maxChars) + "\n…（改动太长，后面没有贴出；需要时用 git diff 自己看）";
    }

    String head(CodingState s) {
        return git.text(Path.of(s.dir), "rev-parse", "HEAD");
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.strip());
        } catch (NumberFormatException e) {
            return 0; // a binary file
        }
    }

    // --- delivery ---

    /**
     * How a local delivery went: merged as {@code commit}, or stopped for the user with {@code problem}; {@code conflicts}
     * (neither): the rebase ran into these files, for the flow to resolve.
     */
    record Merge(String commit, String problem, boolean rebased, List<String> conflicts) {
        Merge(String commit, String problem, boolean rebased) {
            this(commit, problem, rebased, List.of());
        }
    }

    /**
     * Rebases the task's branch onto where the local branch is now and squash-merges it there as one commit. Stops
     * (touching nothing of the user's) on a conflict, uncommitted changes in the way, or the repository having moved
     * to another branch. {@code recheck} runs the checks again after a rebase; false stops the merge.
     */
    Merge mergeLocal(CodingState s, String message, java.util.function.BooleanSupplier recheck) {
        return mergeLocal(s, message, recheck, sha -> { });
    }

    /**
     * As above; {@code committed} gets the merge commit right after it is made, before the worktree is cleaned up,
     * so the task records it while shutdown still waits on this merge. A merge already recorded is not made again.
     */
    Merge mergeLocal(CodingState s, String message, java.util.function.BooleanSupplier recheck,
                     java.util.function.Consumer<String> committed) {
        MergeGuard.enter();
        try {
            return merge(s, message, recheck, committed);
        } finally {
            MergeGuard.exit();
        }
    }

    /** The lock local merges into {@code repoRoot} take, one at a time. */
    static Object repoLock(String repoRoot) {
        return REPO_LOCKS.computeIfAbsent(repoRoot, k -> new Object());
    }

    /** The local branches delivery may land in, for the developer to choose from (and the user to see). */
    String localBranches(CodingState s) {
        List<String> names = git.text(Path.of(s.repoRoot), "for-each-ref", "--format=%(refname:short)", "refs/heads")
                .lines().map(String::strip).filter(n -> !n.isBlank()).sorted().toList();
        return String.join("、", names);
    }

    /** Whether {@code branch} exists locally; false for anything that isn't a plain branch name. */
    boolean hasBranch(CodingState s, String branch) {
        return branch != null && branch.matches("[^\\s~^:?*\\[\\\\]+")
                && git.git(Path.of(s.repoRoot), "rev-parse", "--verify", "--quiet", "refs/heads/" + branch).ok();
    }

    private Merge merge(CodingState s, String message, java.util.function.BooleanSupplier recheck,
                        java.util.function.Consumer<String> committed) {
        Path root = Path.of(s.repoRoot);
        Path dir = Path.of(s.dir);
        synchronized (repoLock(s.repoRoot)) {
            if (s.deliveryResult != null) { // merged before a restart; only the clean-up may be left
                git.git(root, "worktree", "remove", "--force", Machines.abs(Path.of(s.dir)));
                git.git(root, "branch", "-D", s.branch);
                return new Merge(s.deliveryResult, null, false);
            }
            String target = s.deliveryBranch();
            String tip = git.text(root, "rev-parse", target);
            if (mergedAlready(s, dir, root, target)) {
                // Someone merged the branch by hand (the agent itself, told by a spec to "merge into main"): a squash
                // would find nothing to add and its commit fail. It's delivered as it stands there.
                committed.accept(tip);
                git.git(root, "worktree", "remove", "--force", Machines.abs(dir));
                git.git(root, "branch", "-D", s.branch);
                return new Merge(tip, null, false);
            }
            boolean rebased = false;
            if (!tip.equals(s.baseSha)) {
                commitAll(s, LEFTOVERS);
                Git.Result rebase = git.git(dir, 600, Map.of(), "-c", "user.name=" + AGENT_NAME, "-c",
                        "user.email=" + AGENT_EMAIL, "rebase", target);
                if (!rebase.ok()) {
                    List<String> conflicts = unmerged(dir);
                    git.git(dir, "rebase", "--abort");
                    if (!conflicts.isEmpty()) {
                        return new Merge(null, null, false, conflicts);
                    }
                    return new Merge(null, "变基到 " + target + " 失败：" + Git.tail(rebase.output(), 500), false);
                }
                // The new base is only recorded once the rebased tree passes its checks: recorded before, a failed
                // recheck left baseSha at the tip, so the owner's "继续" saw nothing to rebase and merged unverified.
                if (!recheck.getAsBoolean()) {
                    return new Merge(null, "变基到 " + target + " 最新提交后，验证没有通过，所以没有合并。"
                            + "改好之后回复「继续」，会重新变基、重新验证。", true);
                }
                s.baseSha = tip;
                rebased = true;
            }
            String current = git.text(root, "rev-parse", "--abbrev-ref", "HEAD");
            if (!current.equals(target)) {
                return new Merge(null, "你的项目现在在分支 " + current + " 上，不是这次要合并进的 " + target
                        + "。切回 " + target + " 后回复「继续」，就会合并进去。", rebased);
            }
            Git.Result merge = git.git(root, "merge", "--squash", s.branch);
            if (!merge.ok()) {
                git.git(root, "merge", "--abort"); // nothing was merged; the user's own changes stay as they were
                return new Merge(null, "没能合并进 " + target + "：" + Git.tail(merge.output(), 500)
                        + (s.dirtyAtStart.isEmpty() ? ""
                        : "。任务开始时你本地就有 " + String.join("、", s.dirtyAtStart.stream().limit(5).toList())
                        + (s.dirtyAtStart.size() > 5 ? "…" : "") + " 未提交")
                        + "（多半是本地未提交的改动和这次改动碰到了同一个文件：先提交或暂存它们，再回复「继续」）", rebased);
            }
            Git.Result commit = git.git(root, "commit", "-q", "-m", message);
            if (!commit.ok()) {
                commit = git.git(root, "-c", "user.name=" + AGENT_NAME, "-c", "user.email=" + AGENT_EMAIL,
                        "commit", "-q", "-m", message);
                if (!commit.ok()) {
                    git.git(root, "reset", "--merge");
                    return new Merge(null, "没能提交合并：" + Git.tail(commit.output(), 500), rebased);
                }
            }
            String sha = git.text(root, "rev-parse", "HEAD");
            committed.accept(sha);
            git.git(root, "worktree", "remove", "--force", Machines.abs(Path.of(s.dir)));
            git.git(root, "branch", "-D", s.branch);
            return new Merge(sha, null, rebased);
        }
    }

    /**
     * The task's work, all of it committed, is already in {@code target}. Its head may equal baseSha: a delivery that
     * failed after rebasing onto the tip recorded that tip as the base, and a rebase onto a target that holds the
     * branch's commits leaves the branch at that tip. A squash would find nothing to add either way.
     */
    private boolean mergedAlready(CodingState s, Path dir, Path root, String target) {
        Git.Result head = git.git(dir, "rev-parse", "HEAD");
        if (!head.ok()) {
            return false; // no working copy to tell
        }
        Git.Result status = git.git(dir, "status", "--porcelain");
        return status.ok() && status.out().isBlank()
                && git.git(root, "merge-base", "--is-ancestor", head.out().strip(), target).ok();
    }

    // --- resolving a conflicted rebase, in the task's own worktree (the user's checkout is never touched) ---

    /**
     * A commit of the task's that didn't apply cleanly: which one, the files in conflict with their conflicted parts,
     * and what each side did ({@code baseLog}: what landed on the base branch meanwhile; {@code taskLog}: the task's).
     */
    record Conflict(String commit, List<String> files, Map<String, String> hunks, String baseLog, String taskLog) {
    }

    /** The outcome of {@code rebase --continue}: done, the next commit in conflict, or git's complaint. */
    record Continued(boolean done, Conflict next, String error) {
    }

    boolean rebasing(CodingState s) {
        Path dir = Path.of(s.dir);
        for (String what : List.of("rebase-merge", "rebase-apply")) {
            if (machineDirectory(Machines.there(dir, git.text(dir, "rev-parse", "--git-path", what)))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Starts rebasing the task's branch onto where the base branch is now and leaves it stopped at the conflict (null:
     * nothing to rebase, or it went cleanly). A rebase already under way is picked up where it stopped. The branch is
     * squashed into one commit first: it is squash-merged anyway, and so a conflict is resolved once, not once for every
     * commit of the task that touched the same place.
     */
    Conflict startRebase(CodingState s) {
        if (rebasing(s)) {
            return conflict(s);
        }
        String tip = git.text(Path.of(s.repoRoot), "rev-parse", s.deliveryBranch());
        if (tip.equals(s.baseSha)) {
            return null;
        }
        s.rebaseOnto = tip;
        if (s.preRebaseHead == null) {
            s.preRebaseHead = git.text(Path.of(s.dir), "rev-parse", "HEAD");
            s.preRebaseBase = s.baseSha;
        }
        commitAll(s, LEFTOVERS);
        squash(s);
        Git.Result rebase = git.git(Path.of(s.dir), 600, Map.of(), "-c", "user.name=" + AGENT_NAME, "-c",
                "user.email=" + AGENT_EMAIL, "rebase", tip);
        if (rebase.ok()) {
            finishRebase(s);
            return null;
        }
        if (unmerged(Path.of(s.dir)).isEmpty()) {
            abortRebase(s);
            throw new Git.GitException("rebase", rebase.output());
        }
        return conflict(s);
    }

    private void squash(CodingState s) {
        Path dir = Path.of(s.dir);
        String subjects = git.text(dir, "log", "--reverse", "--format=- %s", s.baseSha + "..HEAD");
        if (subjects.lines().count() < 2) {
            return;
        }
        git.text(dir, "reset", "-q", "--soft", s.baseSha);
        git.text(dir, "-c", "user.name=" + AGENT_NAME, "-c", "user.email=" + AGENT_EMAIL, "commit", "-q", "-m",
                "本任务的改动（合并前压成一个提交）\n\n" + subjects);
    }

    private Conflict conflict(CodingState s) {
        Path dir = Path.of(s.dir);
        List<String> files = unmerged(dir);
        Map<String, String> hunks = new java.util.LinkedHashMap<>();
        int budget = 30_000;
        for (String f : files) {
            String h = hunks(dir, f, 6_000);
            if (budget > 0 && !h.isEmpty()) {
                hunks.put(f, h);
                budget -= h.length();
            }
        }
        String onto = s.rebaseOnto == null ? s.deliveryBranch() : s.rebaseOnto;
        String commit = git.git(dir, "log", "-1", "--format=%h %s", "REBASE_HEAD").out().strip();
        String baseLog = git.git(dir, "log", "--format=%h %s%n%b", s.baseSha + ".." + onto, "-n", "30").out().strip();
        String taskLog = git.git(dir, "log", "--format=%h %s%n%b", onto + ".." + s.branch, "-n", "30").out().strip();
        return new Conflict(commit, files, hunks, baseLog, taskLog);
    }

    /** The conflicted parts of a file, each with a few lines around it (capped). */
    private static String hunks(Path dir, String file, int maxChars) {
        List<String> lines;
        try {
            lines = lines(dir, file);
        } catch (IOException | IllegalArgumentException | java.io.UncheckedIOException e) {
            return ""; // deleted on one side, or not text
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).startsWith("<<<<<<<")) {
                continue;
            }
            int end = i;
            while (end < lines.size() && !lines.get(end).startsWith(">>>>>>>")) {
                end++;
            }
            int from = Math.max(0, i - 3), to = Math.min(lines.size() - 1, end + 3);
            sb.append("@@ 第 ").append(from + 1).append(" 行起\n");
            for (int k = from; k <= to; k++) {
                sb.append(lines.get(k)).append("\n");
            }
            i = end;
        }
        return sb.length() <= maxChars ? sb.toString() : sb.substring(0, maxChars) + "\n…（太长，后面没有贴出）";
    }

    private static List<String> lines(Path dir, String file) throws IOException {
        return new String(files().read(WorkspaceRef.of(dir.toString()), file), java.nio.charset.StandardCharsets.UTF_8)
                .lines().toList();
    }

    /**
     * The files still holding conflict markers. A bare {@code =======} line counts only when there are more of them
     * than either side had (a Markdown heading underline is not a marker).
     */
    List<String> markers(CodingState s, List<String> files) {
        Path dir = Path.of(s.dir);
        List<String> left = new ArrayList<>();
        for (String f : files) {
            List<String> lines;
            try {
                lines = lines(dir, f);
            } catch (IOException | IllegalArgumentException | java.io.UncheckedIOException e) {
                continue;
            }
            boolean marked = lines.stream().anyMatch(l -> l.matches("^(<{7}|>{7})( .*)?$"));
            long rules = lines.stream().filter(l -> l.equals("=======")).count();
            if (marked || rules > 0 && rules > Math.max(rules(dir, s.rebaseOnto, f), rules(dir, "REBASE_HEAD", f))) {
                left.add(f);
            }
        }
        return left;
    }

    private long rules(Path dir, String rev, String file) {
        if (rev == null) {
            return 0;
        }
        Git.Result r = git.git(dir, "show", rev + ":" + file);
        return r.ok() ? r.out().lines().filter(l -> l.equals("=======")).count() : 0;
    }

    /** Stages the resolution and goes on with the rebase (a commit the resolution left empty is skipped). */
    Continued continueRebase(CodingState s) {
        Path dir = Path.of(s.dir);
        if (!rebasing(s)) {
            return finished(s); // the agent ran it itself
        }
        stageAll(dir, s.generated);
        unstageCaches(dir, "HEAD");
        boolean empty = git.git(dir, "diff", "--cached", "--quiet").ok();
        Git.Result r = git.git(dir, 600, Map.of("GIT_EDITOR", "true"), "-c", "user.name=" + AGENT_NAME, "-c",
                "user.email=" + AGENT_EMAIL, "rebase", empty ? "--skip" : "--continue");
        if (!rebasing(s)) {
            return finished(s);
        }
        if (!unmerged(dir).isEmpty()) {
            return new Continued(false, conflict(s), null);
        }
        return new Continued(false, null, Git.tail(r.output(), 800));
    }

    /** The change since {@code from} written for the reviewer to page through; its line count. */
    int writeReviewDiff(CodingState s, String from) throws IOException {
        Path dir = Path.of(s.dir);
        ignorePlatformFolder(dir); // the folder is the platform's own: a repository needn't ignore it
        String diff = git.text(dir, "diff", from + "..HEAD");
        files().write(WorkspaceRef.of(dir.toString()), REVIEW_DIFF, diff.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) diff.lines().count();
    }

    /** Where the reviewer finds the change, under the platform's folder (never part of a commit). */
    static final String REVIEW_DIFF = PLATFORM_DIR + "/review.diff";

    /** Keeps the platform's folder out of {@code git status} in a repository whose own .gitignore doesn't list it. */
    private void ignorePlatformFolder(Path dir) {
        Git.Result p = git.git(dir, "rev-parse", "--git-path", "info/exclude");
        if (!p.ok()) {
            return;
        }
        Path file = Machines.there(dir, p.out());
        try {
            // git's own file: in the worktree's repository, which may sit outside the worktree itself
            Path base = Machines.there(dir, git.text(dir, "rev-parse", "--git-common-dir")).normalize().getParent();
            WorkspaceRef ws = WorkspaceRef.of(base.toString());
            String rel = base.relativize(file.normalize()).toString();
            String text = files().stat(ws, rel).isPresent()
                    ? new String(files().read(ws, rel), java.nio.charset.StandardCharsets.UTF_8) : "";
            if (text.lines().noneMatch(l -> l.strip().equals(PLATFORM_DIR + "/") || l.strip().equals(PLATFORM_DIR))) {
                files().write(ws, rel, (text + (text.isEmpty() || text.endsWith("\n") ? "" : "\n") + PLATFORM_DIR + "/\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ignore) {
            // best effort: a worktree whose folder shows as untracked changes nothing about the commit
        }
    }

    /** The files changed since {@code from}, one line each with its line counts: a few dozen lines, not the patches. */
    String stat(CodingState s, String from) {
        Git.Result r = git.git(Path.of(s.dir), "diff", "--stat", from + "..HEAD");
        String out = r.ok() ? r.out().strip() : "";
        return out.length() > 4000 ? out.substring(0, 4000) + "\n…（太长，只显示前面的）" : out;
    }

    /** The tree of HEAD: the content, whichever commits made it. Same tree, same verification result. */
    String tree(CodingState s) {
        Git.Result r = git.git(Path.of(s.dir), "rev-parse", "HEAD^{tree}");
        return r.ok() ? r.out().strip() : null;
    }

    /** Whether the flow can write in the workspace at all (a sandbox may refuse): tried with a temp file. */
    boolean writable(String dir) {
        WorkspaceRef ws = WorkspaceRef.of(dir);
        String probe = ".sa-write-" + java.util.UUID.randomUUID() + ".tmp";
        try {
            files().write(ws, probe, new byte[0]);
            files().delete(ws, probe);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private Continued finished(CodingState s) {
        Path dir = Path.of(s.dir);
        if (s.rebaseOnto == null || !git.git(dir, "merge-base", "--is-ancestor", s.rebaseOnto, "HEAD").ok()) {
            s.rebaseOnto = null;
            return new Continued(false, null, "变基被中止了，分支没有接到 " + s.deliveryBranch() + " 的最新提交上");
        }
        finishRebase(s);
        return new Continued(true, null, null);
    }

    private void finishRebase(CodingState s) {
        s.baseSha = s.rebaseOnto;
        s.rebaseOnto = null;
    }

    /**
     * Puts the task's branch back as it was before the resolve step rebased it: a rebase under way is aborted, and one
     * that went through (with any fixes after it) is reset away.
     */
    void rollbackRebase(CodingState s) {
        abortRebase(s);
        if (s.preRebaseHead != null) {
            git.text(Path.of(s.dir), "reset", "-q", "--hard", s.preRebaseHead);
            s.baseSha = s.preRebaseBase;
        }
        keepRebase(s);
    }

    /** The resolved rebase stands: nothing to go back to any more. */
    void keepRebase(CodingState s) {
        s.preRebaseHead = null;
        s.preRebaseBase = null;
    }

    /** Aborts a rebase under way (the branch back to where that rebase started). */
    void abortRebase(CodingState s) {
        if (rebasing(s)) {
            git.git(Path.of(s.dir), "rebase", "--abort");
        }
        s.rebaseOnto = null;
    }

    /** How the task's change now reads in {@code files}, on top of the base it was rebased onto (capped). */
    String diff(CodingState s, List<String> files, int maxChars) {
        List<String> args = new ArrayList<>(List.of("diff", s.baseSha + "..HEAD", "--"));
        args.addAll(files);
        String d = git.git(Path.of(s.dir), args.toArray(String[]::new)).out();
        return d.length() <= maxChars ? d : d.substring(0, maxChars) + "\n…（太长，后面没有贴出）";
    }

    private List<String> unmerged(Path dir) {
        return git.git(dir, "diff", "--name-only", "--diff-filter=U").out().lines().filter(l -> !l.isBlank()).toList();
    }

    /**
     * Pushes the task's branch; the problem when it couldn't (null when it went). The branch is the task's own and is
     * pushed as it goes, so a squash or rebase since replaces it, unless someone else pushed to it meanwhile.
     */
    String push(CodingState s, Map<String, String> auth) {
        Git.Result r = git.git(Path.of(s.dir), 600, auth, "push", "--force-with-lease=refs/heads/" + s.branch, "-u", "origin",
                "HEAD:refs/heads/" + s.branch);
        if (r.ok()) {
            s.pushed = true;
        }
        return r.ok() ? null : "推送分支失败：" + Git.tail(r.output(), 600);
    }

    /** Throws away a task's working copy (a stopped or deleted task); a local branch goes with its worktree. */
    void discard(CodingState s) {
        if (s.dir == null) {
            return;
        }
        if ("local".equals(s.mode) && s.repoRoot != null) {
            git.git(Path.of(s.repoRoot), "worktree", "remove", "--force", Machines.abs(Path.of(s.dir)));
            git.git(Path.of(s.repoRoot), "branch", "-D", s.branch);
        }
    }

    // --- auth ---

    /**
     * git's auth for a token, as environment variables (never on the command line, where ps would show it), scoped to
     * that one site and with redirects off, so git can't carry it anywhere else.
     */
    static Map<String, String> auth(String site, String connector, String token) {
        if (token == null || token.isBlank() || site == null) {
            return Map.of();
        }
        String user = PullRequests.GITHUB.equals(connector) ? "x-access-token" : "oauth2";
        String basic = Base64.getEncoder().encodeToString((user + ":" + token).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return Map.of("GIT_CONFIG_COUNT", "2",
                "GIT_CONFIG_KEY_0", "http." + site + "/.extraHeader", "GIT_CONFIG_VALUE_0", "Authorization: Basic " + basic,
                "GIT_CONFIG_KEY_1", "http.followRedirects", "GIT_CONFIG_VALUE_1", "false");
    }

    /** The host of a remote, for both https and scp-like (git@host:path) addresses. */
    static String host(String repo) {
        String r = repo.strip();
        if (r.matches("[\\w.-]+@[\\w.-]+:.+")) {
            return r.substring(r.indexOf('@') + 1, r.indexOf(':')).toLowerCase(Locale.ROOT);
        }
        String h = URI.create(r).getHost();
        return h == null ? "" : h.toLowerCase(Locale.ROOT);
    }

    /** owner/name of a remote, without .git. */
    static String path(String repo) {
        String r = repo.strip();
        String p = r.matches("[\\w.-]+@[\\w.-]+:.+") ? r.substring(r.indexOf(':') + 1) : URI.create(r).getPath();
        p = p.replaceAll("^/+", "");
        return p.endsWith(".git") ? p.substring(0, p.length() - 4) : p;
    }
}
