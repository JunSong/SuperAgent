package com.superagent.plugin.coding;

import com.superagent.plugin.api.HarnessState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** What a restart in the middle of a local delivery leaves behind, and what is (and isn't) undone on the next start. */
// MergeGuard counts every merge in this JVM, and these tests assert on that count: they run one at a time,
// and never alongside another class that merges.
@ResourceLock(MergeRecoveryTest.MERGES)
@Execution(ExecutionMode.SAME_THREAD)
class MergeRecoveryTest {

    static final String MERGES = "MergeGuard";

    @TempDir
    Path tmp;

    private final Git git = new Git(Map.of());

    @Test
    void aHalfDoneSquashMergeOfTheTasksBranchIsUndoneAndMergedAgainAsOneCommit() throws Exception {
        CodingState s = taskWithCommit("t1");
        Path root = Path.of(s.repoRoot);
        sh(root, "git", "merge", "--squash", s.branch); // the old process stopped here, before committing
        assertThat(Files.exists(root.resolve(".git/SQUASH_MSG"))).isTrue();

        assertThat(new MergeRecovery(git).repair(s)).isEmpty();

        assertThat(sh(root, "git", "status", "--porcelain")).isBlank();
        assertThat(Files.exists(root.resolve(".git/SQUASH_MSG"))).isFalse();
        String before = sh(root, "git", "rev-list", "--count", "HEAD").strip();
        Workspace.Merge m = new Workspace(git).mergeLocal(s, "deliver t1", () -> true);
        assertThat(m.problem()).isNull();
        assertThat(Integer.parseInt(sh(root, "git", "rev-list", "--count", "HEAD").strip())).isEqualTo(Integer.parseInt(before) + 1);
        assertThat(Files.readString(root.resolve("feature.txt"))).isEqualTo("t1\n");
    }

    @Test
    void aFailedRecheckAfterRebaseIsRunAgainOnTheNextGoInsteadOfMergingUnverified() throws Exception {
        CodingState s = taskWithCommit("t-recheck");
        Path root = Path.of(s.repoRoot);
        Files.writeString(root.resolve("base.txt"), "moved on\n"); // the base branch moved: a rebase is due
        sh(root, "git", "add", "-A");
        sh(root, "git", "commit", "-qm", "base moves on");
        String baseBefore = s.baseSha;
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();

        Workspace.Merge first = new Workspace(git).mergeLocal(s, "deliver t-recheck", () -> checks.incrementAndGet() > 1);
        assertThat(first.problem()).contains("验证没有通过");
        assertThat(s.baseSha).isEqualTo(baseBefore); // the new base is only recorded once the rebased tree passed

        Workspace.Merge second = new Workspace(git).mergeLocal(s, "deliver t-recheck", () -> checks.incrementAndGet() > 1);
        assertThat(second.problem()).isNull();
        assertThat(checks.get()).isEqualTo(2); // "继续" re-verified instead of merging on the old answer
        assertThat(sh(root, "git", "show", "--stat", "--oneline", "-1")).contains("deliver t-recheck");
    }

    @Test
    void aRebaseStoppedInTheTasksWorktreeIsAborted() throws Exception {
        CodingState s = taskWithCommit("t2");
        Path root = Path.of(s.repoRoot);
        Files.writeString(root.resolve("feature.txt"), "main\n"); // main moves on, touching the same file
        sh(root, "git", "add", "-A");
        sh(root, "git", "commit", "-qm", "main change");
        Path wt = Path.of(s.dir);
        new ProcessBuilder("git", "rebase", "main").directory(wt.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(); // conflicts: stops midway
        // The stopped rebase's state lives in rebase-merge (merge backend, git >= 2.26) or rebase-apply (older git).
        Path rebase = Path.of(sh(wt, "git", "rev-parse", "--absolute-git-dir").strip());
        assertThat(Files.isDirectory(rebase.resolve("rebase-merge")) || Files.isDirectory(rebase.resolve("rebase-apply")))
                .isTrue();

        assertThat(new MergeRecovery(git).repair(s)).isEmpty();

        assertThat(Files.exists(rebase.resolve("rebase-merge")) || Files.exists(rebase.resolve("rebase-apply")))
                .isFalse();
        assertThat(sh(wt, "git", "rev-parse", "--abbrev-ref", "HEAD").strip()).isEqualTo(s.branch);
    }

    @Test
    void someoneElsesHalfDoneMergeIsLeftAloneAndReported() throws Exception {
        CodingState s = taskWithCommit("t3");
        Path root = Path.of(s.repoRoot);
        sh(root, "git", "checkout", "-qb", "mine");
        Files.writeString(root.resolve("other.txt"), "mine\n");
        sh(root, "git", "add", "-A");
        sh(root, "git", "commit", "-qm", "my own work");
        sh(root, "git", "checkout", "-q", "main");
        sh(root, "git", "merge", "--squash", "mine");
        String status = sh(root, "git", "status", "--porcelain");

        assertThat(new MergeRecovery(git).repair(s)).singleElement().asString().contains("不是这个任务做的");

        assertThat(sh(root, "git", "status", "--porcelain")).isEqualTo(status);
        assertThat(Files.exists(root.resolve(".git/SQUASH_MSG"))).isTrue();
    }

    @Test
    void shutdownWaitsForAMergeInProgress() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CodingState s = taskWithCommit("t4");
        Path root = Path.of(s.repoRoot);
        Files.writeString(root.resolve("base.txt"), "moved\n"); // main moved: the merge rebases, then rechecks
        sh(root, "git", "add", "-A");
        sh(root, "git", "commit", "-qm", "main moved");
        Thread merging = new Thread(() -> new Workspace(git).mergeLocal(s, "deliver t4", () -> {
            inside.countDown();
            try {
                return release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return false;
            }
        }));
        merging.start();
        assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(MergeGuard.awaitIdle(Duration.ofMillis(300))).isFalse(); // still merging: shutdown keeps waiting
        AtomicBoolean idle = new AtomicBoolean();
        Thread waiter = new Thread(() -> {
            try {
                idle.set(MergeGuard.awaitIdle(Duration.ofSeconds(10)));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        waiter.start();
        release.countDown();
        waiter.join(10_000);
        merging.join(10_000);
        assertThat(idle).isTrue();
        assertThat(Files.readString(root.resolve("feature.txt"))).isEqualTo("t4\n"); // the merge went through
    }

    @Test
    void aWorktreeTheSkillInstallLeftDirtyStillRebasesOntoTheMovedBaseAndMerges() throws Exception {
        CodingState s = taskWithCommit("t5", true);
        Path root = Path.of(s.repoRoot);
        Files.writeString(root.resolve("other.txt"), "main\n"); // main moves on: the merge rebases first
        sh(root, "git", "add", "-A");
        sh(root, "git", "commit", "-qm", "main change");
        Files.delete(Path.of(s.dir).resolve(".superagent/skills/a/SKILL.md")); // installing skills wiped it

        Workspace.Merge m = new Workspace(git).mergeLocal(s, "deliver t5", () -> true);

        assertThat(m.problem()).isNull();
        assertThat(m.rebased()).isTrue();
        assertThat(Files.readString(root.resolve("feature.txt"))).isEqualTo("t5\n");
        assertThat(root.resolve(".superagent/skills/a/SKILL.md")).exists(); // the platform's folder isn't the task's change
    }

    /** The agent merged its branch into main itself (a spec said "merge into main"): refused, not accepted (M2). */
    @Test
    void aBranchAlreadyMergedByHandIsRefusedNotDelivered() throws Exception {
        CodingState s = taskWithCommit("t6");
        Path root = Path.of(s.repoRoot);
        sh(root, "git", "merge", "-q", "--ff-only", s.branch);
        String tip = sh(root, "git", "rev-parse", "HEAD").strip();

        Workspace.Merge m = new Workspace(git).mergeLocal(s, "deliver t6", () -> true);

        assertThat(m.commit()).isNull();
        assertThat(m.problem()).contains("已拒绝交付");
        assertThat(sh(root, "git", "rev-parse", "HEAD").strip()).isEqualTo(tip); // the branch is left as found
        assertThat(sh(root, "git", "branch", "--list", s.branch)).isNotBlank(); // kept for the person to inspect
        assertThat(Path.of(s.dir)).exists();
    }

    /** As above, after a failed delivery that had rebased the branch onto that tip and recorded it as the base. */
    @Test
    void aBranchMergedByHandIsRefusedAfterAFailedDeliveryRebasedIt() throws Exception {
        CodingState s = taskWithCommit("t7");
        Path root = Path.of(s.repoRoot);
        sh(root, "git", "merge", "-q", "--ff-only", s.branch);
        String tip = sh(root, "git", "rev-parse", "HEAD").strip();
        s.baseSha = tip;

        Workspace.Merge m = new Workspace(git).mergeLocal(s, "deliver t7", () -> true);

        assertThat(m.commit()).isNull();
        assertThat(m.problem()).contains("已拒绝交付");
        assertThat(sh(root, "git", "branch", "--list", s.branch)).isNotBlank();
    }

    /** A local repository on main, and the task's worktree on agent/{id} with one commit. */
    private CodingState taskWithCommit(String id) throws Exception {
        return taskWithCommit(id, false);
    }

    /** {@code trackedSkill}: the repository tracks a file under the platform's .superagent/ folder. */
    private CodingState taskWithCommit(String id, boolean trackedSkill) throws Exception {
        Path root = Files.createDirectories(tmp.resolve("repo-" + id));
        sh(root, "git", "init", "-q");
        sh(root, "git", "symbolic-ref", "HEAD", "refs/heads/main");
        sh(root, "git", "config", "user.name", "t");
        sh(root, "git", "config", "user.email", "t@t");
        Files.writeString(root.resolve("base.txt"), "base\n");
        if (trackedSkill) {
            Files.createDirectories(root.resolve(".superagent/skills/a"));
            Files.writeString(root.resolve(".superagent/skills/a/SKILL.md"), "tracked skill\n");
        }
        sh(root, "git", "add", "-A");
        sh(root, "git", "commit", "-qm", "init");
        String branch = "agent/" + id;
        Path wt = tmp.resolve("wt-" + id);
        sh(root, "git", "worktree", "add", "-q", "-b", branch, wt.toString());
        Files.writeString(wt.resolve("feature.txt"), id + "\n");
        sh(wt, "git", "add", "-A");
        sh(wt, "git", "commit", "-qm", "task " + id);

        CodingState s = new CodingState();
        s.mode = "local";
        s.repo = root.toString();
        s.repoRoot = root.toRealPath().toString();
        s.baseBranch = "main";
        s.baseSha = sh(root, "git", "rev-parse", "main").strip();
        s.branch = branch;
        s.dir = wt.toString();
        s.delivery = "merge";
        return s;
    }

    private static String sh(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as(String.join(" ", cmd) + ": " + out).isZero();
        return out;
    }
}
