package com.superagent.runtime.sandbox;

import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.TenantContext;
import com.superagent.runtime.cli.CliHomes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Confines a process run on a user's behalf (an agent CLI, a coding task's build) to what it needs: its workspace,
 * its company's CLI state, the system's programs. Everything else — other companies' workspaces, the server's data
 * and key file, the operator's home — isn't there at all. On Linux this is bubblewrap: a fresh mount namespace with
 * only those paths bound in, its own pid namespace, killed with its parent. The network stays shared: the CLI has to
 * reach the model and the platform's MCP endpoint.
 *
 * <p>{@code superagent.runtime.sandbox.mode}: {@code auto} (bubblewrap when it works here, else none, with a
 * warning), {@code bwrap} (required: a run refuses to start without it), {@code off}.
 */
@Component
public class RunSandbox {

    private static final Logger log = LoggerFactory.getLogger(RunSandbox.class);

    /** The system: programs and libraries, read-only. */
    private static final List<String> SYSTEM = List.of("/usr", "/bin", "/sbin", "/lib", "/lib32", "/lib64", "/opt",
            "/nix", "/run/systemd/resolve");
    /**
     * The few files of {@code /etc} a program needs (names, DNS, certificates, time zone, linker), not the whole
     * directory: service files and env files there can hold the server's own secrets.
     */
    private static final List<String> ETC = List.of("/etc/resolv.conf", "/etc/hosts", "/etc/nsswitch.conf",
            "/etc/host.conf", "/etc/gai.conf", "/etc/passwd", "/etc/group", "/etc/localtime", "/etc/timezone",
            "/etc/ssl", "/etc/ca-certificates", "/etc/pki", "/etc/ld.so.cache", "/etc/ld.so.conf", "/etc/ld.so.conf.d",
            "/etc/alternatives", "/etc/java-17-openjdk", "/etc/java-21-openjdk", "/etc/mime.types", "/etc/gitconfig");
    /** Variables runners set to a CLI's own state directory: bound writable. */
    private static final List<String> STATE_DIRS = List.of("CLAUDE_CONFIG_DIR", "CODEX_HOME", "KIMI_CODE_HOME",
            "MINIMAX_DATA_DIR", "GEMINI_CLI_HOME", "GROK_HOME");
    /** Variables naming a toolchain a build needs: bound read-only. */
    private static final List<String> TOOLCHAINS = List.of("JAVA_HOME", "MAVEN_HOME", "M2_HOME", "GRADLE_HOME", "GOROOT",
            "NVM_DIR", "PNPM_HOME");

    private static volatile RunSandbox current = new RunSandbox("off", "bwrap");

    private final String bwrap;
    private final boolean active;
    /** No bubblewrap here, but on macOS: Claude Code's own sandbox (Seatbelt) confines its commands' writes instead. */
    private final boolean claudeOwn;

    public RunSandbox(@Value("${superagent.runtime.sandbox.mode:auto}") String mode,
                      @Value("${superagent.runtime.sandbox.bwrap:bwrap}") String bwrap) {
        this.bwrap = bwrap;
        String m = mode == null ? "auto" : mode.strip().toLowerCase(Locale.ROOT);
        this.active = switch (m) {
            case "off", "none", "false" -> false;
            case "bwrap" -> {
                if (!works(bwrap)) {
                    throw new IllegalStateException("superagent.runtime.sandbox.mode=bwrap, but bubblewrap ("
                            + bwrap + ") can't run here: install it, or allow unprivileged user namespaces");
                }
                yield true;
            }
            default -> works(bwrap);
        };
        this.claudeOwn = !active && !"off".equals(m) && !"none".equals(m) && !"false".equals(m)
                && System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
        if (!"off".equals(m) && !"none".equals(m) && !"false".equals(m)) {
            if (active) {
                log.info("Agent runs are sandboxed with bubblewrap: each sees only its workspace and its company's CLI state");
            } else {
                log.warn("Agent runs are NOT sandboxed (bubblewrap isn't available on this machine): an agent can read any "
                        + "file this server's user can. Install bubblewrap on Linux for a shared deployment.");
            }
        }
        current = this;
    }

    /** The sandbox the server started with (off in unit tests). */
    public static RunSandbox current() {
        return current;
    }

    public boolean active() {
        return active;
    }

    /**
     * Whether a Claude run should turn on Claude Code's own sandbox: on a Mac (a developer's machine) bubblewrap
     * can't run, and without it Claude's commands could write anywhere the server's user can, where Codex's own
     * sandbox already keeps it to the workspace and the configured directories.
     */
    public boolean claudeOwnSandbox() {
        return claudeOwn;
    }

    /**
     * Rewrites {@code pb} to run inside the sandbox, in {@code workdir}, given what its environment says it needs
     * (call it last, after the environment and the resolved command are set). Unchanged when the sandbox is off.
     */
    public ProcessBuilder confine(ProcessBuilder pb, Path workdir) {
        return confine(pb, workdir, List.of());
    }

    /** As above, with {@code writable} (the admin's configured code directories) bound in writable too. */
    public ProcessBuilder confine(ProcessBuilder pb, Path workdir, List<String> writable) {
        if (!active) {
            return pb;
        }
        pb.command(command(pb.command(), pb.environment(), workdir, writable));
        return pb;
    }

    List<String> command(List<String> cmd, Map<String, String> env, Path workdir) {
        return command(cmd, env, workdir, List.of());
    }

    List<String> command(List<String> cmd, Map<String, String> env, Path workdir, List<String> writable) {
        Path work = workdir.toAbsolutePath().normalize();
        List<String> args = new ArrayList<>(List.of(bwrap, "--die-with-parent", "--new-session",
                "--unshare-pid", "--unshare-ipc", "--unshare-uts", "--unshare-cgroup-try",
                "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp", "--setenv", "TMPDIR", "/tmp"));
        SYSTEM.forEach(p -> roBind(args, Path.of(p)));
        ETC.forEach(p -> roBind(args, Path.of(p)));
        // Where the CLIs and toolchains are installed, read-only (an npm prefix under a home: only its programs).
        Set<Path> tools = new LinkedHashSet<>();
        for (String dir : env.getOrDefault("PATH", "").split(File.pathSeparator)) {
            if (!dir.isBlank()) {
                Path d = Path.of(dir).toAbsolutePath().normalize();
                Path prefix = "bin".equals(String.valueOf(d.getFileName())) ? d.getParent() : null;
                if (prefix != null) {
                    List.of("bin", "lib", "lib64", "libexec").forEach(sub -> tools.add(prefix.resolve(sub)));
                } else {
                    tools.add(d);
                }
            }
        }
        if (!cmd.isEmpty() && cmd.get(0).startsWith("/")) {
            tools.add(Path.of(cmd.get(0)).getParent());
        }
        TOOLCHAINS.stream().map(env::get).filter(v -> v != null && v.startsWith("/")).map(Path::of).forEach(tools::add);
        tools.forEach(p -> roBind(args, p));

        // The company's CLI state (sessions, configs, temp files with keys) and whatever state dir a runner named.
        boolean inCompany = TenantContext.current().isPresent();
        Path company = inCompany ? CliHomes.companyDir(null) : null;
        if (company != null) {
            bind(args, company, company);
        }
        STATE_DIRS.stream().map(env::get).filter(v -> v != null && v.startsWith("/")).map(Path::of)
                .forEach(p -> bind(args, p, p));
        // HOME: a CLI that set it to its own state dir keeps that; otherwise the company gets a home of its own
        // (caches, dotfiles), never the operator's. The built-in company is the operator's: it keeps the machine's
        // own CLI logins and config.
        String home = env.get("HOME");
        if (company != null && home != null && home.startsWith("/") && !Path.of(home).startsWith(company)) {
            bind(args, CliHomes.companyDir("home"), Path.of(home));
            if (TenantContext.current().map(Company.DEFAULT_ID::equals).orElse(false)) {
                for (String own : List.of(".claude", ".claude.json", ".codex")) {
                    Path p = Path.of(home, own);
                    if (Files.exists(p)) {
                        bind(args, p, p);
                    }
                }
            }
        }
        // The workspace, and the repository a git worktree there belongs to (a coding task commits into it).
        bind(args, work, work);
        gitCommonDir(work).ifPresent(git -> bind(args, git, git));
        writable.stream().filter(d -> d != null && d.startsWith("/")).map(Path::of).filter(Files::isDirectory)
                .forEach(d -> bind(args, d, d));
        args.addAll(List.of("--chdir", work.toString(), "--"));
        args.addAll(cmd);
        return args;
    }

    private static void roBind(List<String> args, Path p) {
        args.addAll(List.of("--ro-bind-try", p.toString(), p.toString()));
    }

    private static void bind(List<String> args, Path source, Path target) {
        try {
            if (!Files.exists(source)) {
                Files.createDirectories(source);
            }
        } catch (IOException e) {
            return; // can't make it: leave it out rather than fail the run's start
        }
        args.addAll(List.of("--bind", source.toAbsolutePath().normalize().toString(),
                target.toAbsolutePath().normalize().toString()));
    }

    /**
     * A worktree's {@code .git} is a file pointing into the main repository: that repository's git dir, bound writable
     * so the run can commit. The workspace is the agent's to write, so the pointer alone is never trusted (an agent
     * could aim it at any directory and have the next run mount it): it counts only when it has git's own shape,
     * {@code <repo>/.git/worktrees/<name>}, and that entry's back-pointer ({@code gitdir} file, written by
     * {@code git worktree add}, outside the workspace) names this very workspace.
     */
    static java.util.Optional<Path> gitCommonDir(Path work) {
        Path dotGit = work.resolve(".git");
        if (!Files.isRegularFile(dotGit, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return java.util.Optional.empty();
        }
        try {
            String line = Files.readString(dotGit).strip();
            if (!line.startsWith("gitdir:")) {
                return java.util.Optional.empty();
            }
            Path entry = work.resolve(line.substring(7).strip()).toRealPath(); // <repo>/.git/worktrees/<name>
            Path worktrees = entry.getParent();
            Path common = worktrees == null ? null : worktrees.getParent();
            if (common == null || !"worktrees".equals(String.valueOf(worktrees.getFileName()))
                    || !".git".equals(String.valueOf(common.getFileName()))) {
                return java.util.Optional.empty();
            }
            Path back = entry.resolve("gitdir");
            if (!Files.isRegularFile(back)) {
                return java.util.Optional.empty();
            }
            Path named = Path.of(Files.readString(back).strip());
            if (!named.isAbsolute() || !Files.exists(named)
                    || !named.toRealPath().equals(dotGit.toRealPath())) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(common);
        } catch (IOException | RuntimeException e) {
            return java.util.Optional.empty();
        }
    }

    /** Whether bubblewrap can actually make a sandbox here (installed, and user namespaces allowed). */
    private static boolean works(String bwrap) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            return false;
        }
        try {
            Process p = new ProcessBuilder(bwrap, "--ro-bind", "/", "/", "--unshare-pid", "true")
                    .redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
