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
class BwrapSandboxTest {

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
        BwrapSandbox box = new BwrapSandbox("bwrap");
        Map<String, String> env = Map.of("PATH", npm + ":/usr/bin", "HOME", tmp.resolve("home").toString());

        List<String> args = TenantContext.call("acme", () -> box.command(List.of(npm.resolve("claude").toString(), "-p", "hi"), env, ws, List.of()));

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

        // A tool's own install deeper under the home comes whole (a JDK needs its conf/); a prefix right under it doesn't.
        Path jdk = Files.createDirectories(tmp.resolve("home/.sdkman/candidates/java/current/bin"));
        Map<String, String> withJdk = Map.of("PATH", npm + ":" + jdk, "HOME", tmp.resolve("home").toString());
        List<List<String>> jdkRo = binds(TenantContext.call("acme", () -> box.command(List.of("claude"), withJdk, ws, List.of())), "--ro-bind-try");
        String jdkHome = jdk.getParent().toString();
        assertThat(jdkRo).contains(List.of(jdkHome, jdkHome));
        assertThat(jdkRo).noneMatch(b -> b.get(0).equals(tmp.resolve("home/.npm-global").toString()));

        // A CLI installed under the home, as a link (Claude Code's own installer): its real place is bound too, and
        // after the company's home, which would otherwise hide it.
        Path versions = Files.createDirectories(tmp.resolve("home/.local/share/claude/versions"));
        Path real = Files.writeString(versions.resolve("2.0.0"), "");
        Path link = Files.createSymbolicLink(Files.createDirectories(tmp.resolve("home/.local/bin")).resolve("claude"), real);
        List<String> linked = TenantContext.call("acme", () -> box.command(List.of(link.toString()), env, ws, List.of()));
        int homeAt = linked.indexOf(tmp.resolve("home").toString());
        int versionsAt = linked.indexOf(versions.toRealPath().toString());
        int binAt = linked.indexOf(link.getParent().toString());
        assertThat(versionsAt).as("the link's real place").isPositive();
        assertThat(homeAt).as("HOME before what's under it").isLessThan(versionsAt).isLessThan(binAt);

        // The built-in company is the operator's: it keeps the machine's own CLI logins (Claude, Qoder CN) and Maven
        // repository.
        Files.createDirectories(tmp.resolve("home/.claude"));
        Files.createDirectories(tmp.resolve("home/.qoder-cn"));
        Files.createDirectories(tmp.resolve("home/.m2"));
        List<String> own = TenantContext.call(Company.DEFAULT_ID, () -> box.command(List.of("claude"), env, ws, List.of()));
        String dotClaude = tmp.resolve("home/.claude").toString(), m2 = tmp.resolve("home/.m2").toString();
        String qoder = tmp.resolve("home/.qoder-cn").toString();
        assertThat(binds(own, "--bind")).contains(List.of(dotClaude, dotClaude), List.of(qoder, qoder), List.of(m2, m2));
        assertThat(binds(args, "--bind")).noneMatch(b -> b.get(0).equals(dotClaude) || b.get(0).equals(m2));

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
        assertThat(RunView.gitCommonDir(ws)).contains(tmp.resolve("repo/.git").toRealPath());
        assertThat(RunView.gitCommonDir(tmp)).isEmpty();

        // The workspace is the agent's: a pointer it wrote itself, at a directory git never linked here, is ignored.
        Path secret = Files.createDirectories(tmp.resolve("operator/.git/worktrees/x"));
        Path other = Files.createDirectories(tmp.resolve("other-ws"));
        Files.writeString(secret.resolve("gitdir"), other.resolve(".git") + "\n");
        Files.writeString(ws.resolve(".git"), "gitdir: " + secret + "\n");
        assertThat(RunView.gitCommonDir(ws)).isEmpty();
        Files.writeString(ws.resolve(".git"), "gitdir: " + tmp.resolve("operator") + "\n"); // not git's shape at all
        assertThat(RunView.gitCommonDir(ws)).isEmpty();
        ProcessBuilder off = new ProcessBuilder("x");
        RunSandbox.OFF.confine(off, ws, List.of()).run();
        assertThat(off.command()).containsExactly("x");
    }
}
