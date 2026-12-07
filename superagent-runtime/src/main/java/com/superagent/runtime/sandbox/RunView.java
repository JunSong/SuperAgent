package com.superagent.runtime.sandbox;

import com.superagent.core.tenant.TenantContext;
import com.superagent.runtime.cli.CliHomes;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a sandboxed run sees, whatever confines it: its workspace, its company's CLI state, the system's programs.
 * Everything else — other companies' workspaces, the Worker's data and credential, the operator's home — isn't there
 * at all. The view is mounts in order (a later one hides what an earlier one put under it); bubblewrap and Docker each
 * make it their own way ({@link BwrapSandbox}, {@link DockerSandbox}).
 */
final class RunView {

    /** {@code source} on this machine shown at {@code target} in the run. */
    record Mount(Path source, Path target, boolean writable) {
    }

    final List<Mount> mounts;
    final Path workdir;

    private RunView(List<Mount> mounts, Path workdir) {
        this.mounts = mounts;
        this.workdir = workdir;
    }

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
    /**
     * Under a home, where the CLIs keep their own login and config, and the Maven repository: what a company that runs
     * as the operator (an employee's own computer, or the built-in company) keeps of the machine's home.
     */
    private static final List<String> OWN_LOGINS = List.of(".claude", ".claude.json", ".codex", ".qoder-cn", ".m2");
    /** Variables naming a toolchain a build needs: bound read-only. */
    private static final List<String> TOOLCHAINS = List.of("JAVA_HOME", "MAVEN_HOME", "M2_HOME", "GRADLE_HOME", "GOROOT",
            "NVM_DIR", "PNPM_HOME");

    /**
     * What a run of {@code cmd} in {@code workdir} may see. Mounts apply in order and a later one hides what an
     * earlier one put under it, so HOME (a company's own, over the operator's) goes first and the programs installed
     * under it are bound on top.
     */
    static RunView of(List<String> cmd, Map<String, String> env, Path workdir, List<String> writable) {
        Path work = workdir.toAbsolutePath().normalize();
        List<Mount> args = new ArrayList<>();
        SYSTEM.forEach(p -> roBind(args, Path.of(p)));
        ETC.forEach(p -> roBind(args, Path.of(p)));
        boolean inCompany = TenantContext.current().isPresent();
        Path company = inCompany ? CliHomes.companyDir(null) : null;
        bindHome(args, env, company);
        tools(cmd, env).forEach(p -> roBind(args, p));
        // The company's CLI state (sessions, configs, temp files with keys) and whatever state dir a runner named.
        if (company != null) {
            bind(args, company, company);
        }
        STATE_DIRS.stream().map(env::get).filter(v -> v != null && v.startsWith("/")).map(Path::of)
                .forEach(p -> bind(args, p, p));
        // The workspace, and the repository a git worktree there belongs to (a coding task commits into it).
        bind(args, work, work);
        gitCommonDir(work).ifPresent(git -> bind(args, git, git));
        writable.stream().filter(d -> d != null && d.startsWith("/")).map(Path::of).filter(Files::isDirectory)
                .forEach(d -> bind(args, d, d));
        return new RunView(List.copyOf(args), work);
    }

    /**
     * HOME: a CLI that set it to its own state dir keeps that; otherwise the company gets a home of its own (caches,
     * dotfiles), never the operator's. A company that runs as the operator (CliHomes) keeps the machine's own CLI
     * logins and config, and its Maven repository and settings (mirrors): a build there works offline as on the
     * machine itself.
     */
    private static void bindHome(List<Mount> args, Map<String, String> env, Path company) {
        String home = env.get("HOME");
        if (company == null || home == null || !home.startsWith("/") || Path.of(home).startsWith(company)) {
            return;
        }
        bind(args, CliHomes.companyDir("home"), Path.of(home));
        if (CliHomes.runsAsOperator()) {
            for (String own : OWN_LOGINS) {
                Path p = Path.of(home, own);
                if (Files.exists(p)) {
                    bind(args, p, p);
                }
            }
        }
    }

    /**
     * Where the CLIs and toolchains are installed, read-only. A prefix right under the home ({@code ~/.local},
     * {@code ~/.npm-global}, {@code ~/.cargo}) also keeps config and tokens there: only its programs. One deeper is a
     * tool's own install ({@code ~/.sdkman/candidates/java/current}), which needs all of itself: a JDK its
     * {@code conf/}, Maven its {@code boot/}. The program itself also where its link really points: Claude Code's own
     * installer puts {@code ~/.local/bin/claude} as a link into {@code ~/.local/share/claude/versions}.
     */
    private static Set<Path> tools(List<String> cmd, Map<String, String> env) {
        Set<Path> tools = new LinkedHashSet<>();
        String home = env.get("HOME");
        Path homeDir = home != null && home.startsWith("/") ? Path.of(home).normalize() : null;
        for (String dir : env.getOrDefault("PATH", "").split(File.pathSeparator)) {
            if (!dir.isBlank()) {
                Path d = Path.of(dir).toAbsolutePath().normalize();
                Path prefix = "bin".equals(String.valueOf(d.getFileName())) ? d.getParent() : null;
                if (prefix == null) {
                    tools.add(d);
                } else if (homeDir != null && prefix.startsWith(homeDir) && homeDir.relativize(prefix).getNameCount() >= 2) {
                    tools.add(prefix);
                } else {
                    List.of("bin", "lib", "lib64", "libexec").forEach(sub -> tools.add(prefix.resolve(sub)));
                }
            }
        }
        if (!cmd.isEmpty() && cmd.get(0).startsWith("/")) {
            Path program = Path.of(cmd.get(0));
            tools.add(program.getParent());
            try {
                tools.add(program.toRealPath().getParent());
            } catch (IOException e) {
                // not there: starting it reports that
            }
        }
        TOOLCHAINS.stream().map(env::get).filter(v -> v != null && v.startsWith("/")).map(Path::of).forEach(tools::add);
        return tools;
    }

    /** Read-only, if it's there when the run starts. */
    private static void roBind(List<Mount> args, Path p) {
        Path n = p.toAbsolutePath().normalize();
        args.add(new Mount(n, n, false));
    }

    /** Writable; a missing directory is made first. */
    private static void bind(List<Mount> args, Path source, Path target) {
        try {
            if (!Files.exists(source)) {
                Files.createDirectories(source);
            }
        } catch (IOException e) {
            return; // can't make it: leave it out rather than fail the run's start
        }
        args.add(new Mount(source.toAbsolutePath().normalize(), target.toAbsolutePath().normalize(), true));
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
}
