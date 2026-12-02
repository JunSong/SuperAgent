package com.superagent.runtime.sandbox;

import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.TenantContext;
import com.superagent.runtime.cli.CliHomesAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a sandboxed run can see: its workspace, its company's CLI state and the system's programs — not the server's
 * data, another company, the operator's home or {@code /etc} as a whole. (The command line is checked here; this
 * machine may not have bubblewrap.)
 */
@Isolated // sets the process-wide CLI home root
class RunSandboxTest {

    private static List<List<String>> binds(List<String> args, String flag) {
        List<List<String>> out = new ArrayList<>();
        for (int i = 0; i < args.size() - 2; i++) {
            if (args.get(i).equals(flag)) {
                out.add(List.of(args.get(i + 1), args.get(i + 2)));
            }
        }
        return out;
    }

    @Test
    void aRunSeesItsWorkspaceAndItsCompanyOnly(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("cli-home");
        CliHomesAccess.setRoot(root);
        Path ws = Files.createDirectories(tmp.resolve("data/workspaces/acme/a1"));
        Path npm = Files.createDirectories(tmp.resolve("home/.npm-global/bin"));
        RunSandbox box = new RunSandbox("off", "bwrap");
        Map<String, String> env = Map.of("PATH", npm + ":/usr/bin", "HOME", tmp.resolve("home").toString());

        List<String> args = TenantContext.call("acme", () -> box.command(List.of(npm.resolve("claude").toString(), "-p", "hi"), env, ws));

        List<List<String>> rw = binds(args, "--bind");
        List<List<String>> ro = binds(args, "--ro-bind-try");
        String acme = root.toAbsolutePath().normalize().resolve("acme").toString();
        assertThat(rw).contains(List.of(ws.toString(), ws.toString()), List.of(acme, acme));
        assertThat(rw).contains(List.of(acme + "/home", tmp.resolve("home").toString())); // a home of its own
        assertThat(rw).noneMatch(b -> b.get(0).contains("/beta") || b.get(0).equals(tmp.resolve("data").toString()));
        assertThat(ro).contains(List.of("/usr", "/usr"), List.of("/etc/resolv.conf", "/etc/resolv.conf"));
        assertThat(ro).noneMatch(b -> b.get(0).equals("/etc") || b.get(0).equals("/") || b.get(0).equals(tmp.resolve("home").toString()));
        assertThat(ro).contains(List.of(tmp.resolve("home/.npm-global/lib").toString(), tmp.resolve("home/.npm-global/lib").toString()));
        assertThat(args).containsSequence("--chdir", ws.toString(), "--", npm.resolve("claude").toString(), "-p", "hi");
        assertThat(args).contains("--die-with-parent", "--unshare-pid");

        // The built-in company is the operator's: it keeps the machine's own Claude login.
        Files.createDirectories(tmp.resolve("home/.claude"));
        List<String> own = TenantContext.call(Company.DEFAULT_ID, () -> box.command(List.of("claude"), env, ws));
        String dotClaude = tmp.resolve("home/.claude").toString();
        assertThat(binds(own, "--bind")).contains(List.of(dotClaude, dotClaude));
        assertThat(binds(args, "--bind")).noneMatch(b -> b.get(0).equals(dotClaude));

        // The admin's code directories are writable too; a missing one is left out rather than made.
        Path repo = Files.createDirectories(tmp.resolve("srv/repo"));
        List<String> withRepo = TenantContext.call("acme", () -> box.command(List.of("claude"), env, ws,
                List.of(repo.toString(), tmp.resolve("srv/gone").toString(), "relative/dir")));
        assertThat(binds(withRepo, "--bind")).contains(List.of(repo.toString(), repo.toString()))
                .noneMatch(b -> b.get(0).contains("gone") || b.get(0).contains("relative"));
        assertThat(Files.exists(tmp.resolve("srv/gone"))).isFalse();
    }

    @Test
    void aWorktreeBringsItsRepositorysGitDir(@TempDir Path tmp) throws Exception {
        Path entry = Files.createDirectories(tmp.resolve("repo/.git/worktrees/t1"));
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Files.writeString(ws.resolve(".git"), "gitdir: " + entry + "\n");
        Files.writeString(entry.resolve("gitdir"), ws.resolve(".git") + "\n"); // what `git worktree add` writes
        assertThat(RunSandbox.gitCommonDir(ws)).contains(tmp.resolve("repo/.git").toRealPath());
        assertThat(RunSandbox.gitCommonDir(tmp)).isEmpty();

        // The workspace is the agent's: a pointer it wrote itself, at a directory git never linked here, is ignored.
        Path secret = Files.createDirectories(tmp.resolve("operator/.git/worktrees/x"));
        Path other = Files.createDirectories(tmp.resolve("other-ws"));
        Files.writeString(secret.resolve("gitdir"), other.resolve(".git") + "\n");
        Files.writeString(ws.resolve(".git"), "gitdir: " + secret + "\n");
        assertThat(RunSandbox.gitCommonDir(ws)).isEmpty();
        Files.writeString(ws.resolve(".git"), "gitdir: " + tmp.resolve("operator") + "\n"); // not git's shape at all
        assertThat(RunSandbox.gitCommonDir(ws)).isEmpty();
        assertThat(new RunSandbox("off", "bwrap").confine(new ProcessBuilder("x"), ws).command()).containsExactly("x");
    }
}
