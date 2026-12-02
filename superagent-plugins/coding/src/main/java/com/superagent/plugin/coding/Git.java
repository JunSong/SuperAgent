package com.superagent.plugin.coding;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Runs git (and the checks) as plain processes with a time limit, keeping what they printed. */
final class Git {

    record Result(int exit, String out, String err, long millis) {
        boolean ok() {
            return exit == 0;
        }

        String output() {
            return (out + (err.isBlank() ? "" : "\n" + err)).strip();
        }
    }

    private static final boolean WINDOWS_OS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");

    private final Map<String, String> env;

    /**
     * The git program to start, per PATH: the binary itself from its exec path rather than whatever "git" is first on
     * the PATH. On macOS that is /usr/bin/git, a shim that looks the real one up through xcrun on every call, which
     * about doubles the cost of each of the many short git commands a coding task runs.
     */
    private static final Map<String, String> PROGRAM = new java.util.concurrent.ConcurrentHashMap<>();

    /** {@code env}: added to every process (PATH, and git's auth header when pushing). */
    Git(Map<String, String> env) {
        this.env = env;
    }

    Result git(Path dir, String... args) {
        return git(dir, 600, Map.of(), args);
    }

    Result git(Path dir, int timeoutSeconds, Map<String, String> extraEnv, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(program(dir));
        cmd.addAll(HARDENING);
        cmd.addAll(noExternalDiff(args));
        // In the agent's working copy (a worktree), inside the sandbox too: its config and attributes are the agent's to
        // write, and some of what they can name (filter, textconv and merge drivers) runs whatever command they say.
        // Commands on the main repository (adding a worktree elsewhere, merging into the local branch) need paths the
        // sandbox doesn't bind; they run hardened but unconfined.
        return run(cmd, dir, timeoutSeconds, extraEnv, false, isWorktree(dir));
    }

    /** Commands that print a diff: git would hand it to the repository's external diff program or textconv filter. */
    private static final java.util.Set<String> DIFFING = java.util.Set.of("diff", "show", "log", "format-patch", "whatchanged");

    /**
     * {@code args} with {@code --no-ext-diff --no-textconv} right after a diff-printing subcommand: an empty
     * {@code diff.external} breaks git, so external diff programs and textconv filters (named in config the agent can
     * write) are switched off per command instead.
     */
    static List<String> noExternalDiff(String... args) {
        List<String> out = new ArrayList<>(List.of(args));
        for (int i = 0; i < out.size(); i++) {
            String a = out.get(i);
            if ("-c".equals(a) || "-C".equals(a)) {
                i++; // its value
                continue;
            }
            if (!a.startsWith("-")) { // the subcommand
                if (DIFFING.contains(a)) {
                    out.addAll(i + 1, List.of("--no-ext-diff", "--no-textconv"));
                }
                break;
            }
        }
        return out;
    }

    /** A worktree's {@code .git} is a file pointing into its repository; the main repository's is a directory. */
    static boolean isWorktree(Path dir) {
        return java.nio.file.Files.isRegularFile(dir.resolve(".git"), java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Ahead of every git command: nothing the agent can put in the repository (it writes the working copy, and a
     * worktree shares its repository's config) gets to run programs through git's own hooks and helpers. Command-line
     * {@code -c} beats repository config. Drivers with names of the agent's choosing (diff.external, filter, textconv,
     * merge drivers) can't be emptied here (an empty diff.external makes git fail); for them git runs in the sandbox
     * (see {@link #git(Path, int, Map, String...)}).
     */
    static final List<String> HARDENING = List.of(
            "-c", "core.quotepath=false",
            "-c", "core.hooksPath=" + (WINDOWS_OS ? "NUL" : "/dev/null"), // hooks: pre-commit, pre-push, post-checkout…
            "-c", "core.fsmonitor=false",                                 // a program git runs on status / add
            "-c", "core.sshCommand=ssh",                                  // the transport for ssh remotes
            "-c", "core.gitProxy=",
            "-c", "core.askPass=",
            "-c", "credential.helper=",                                   // auth comes from our env only
            "-c", "protocol.ext.allow=never",                             // ext:: runs an arbitrary command
            "-c", "uploadpack.packObjectsHook=",
            "-c", "sequence.editor=true",
            "-c", "core.editor=true");

    private String program(Path dir) {
        String path = env.getOrDefault("PATH", System.getenv("PATH"));
        return PROGRAM.computeIfAbsent(path == null ? "" : path, p -> {
            Result r = run(List.of("git", "--exec-path"), dir, 30, Map.of(), false, false);
            if (r.ok()) {
                Path real = Path.of(r.out().strip(), "git");
                if (java.nio.file.Files.isExecutable(real)) {
                    return real.toString();
                }
            }
            return "git";
        });
    }

    /** A check, through the shell, as a person would type it. */
    Result shell(Path dir, String command, int timeoutSeconds) {
        java.util.Optional<Path> bash = WINDOWS ? GIT_BASH.computeIfAbsent(searchPath(), Git::gitBash) : java.util.Optional.empty();
        return run(shellCommand(command, WINDOWS, bash), dir, timeoutSeconds, Map.of(), true, true);
    }

    private static final boolean WINDOWS = WINDOWS_OS;
    private static final Map<String, java.util.Optional<Path>> GIT_BASH = new java.util.concurrent.ConcurrentHashMap<>();

    private String searchPath() {
        String path = env.getOrDefault("PATH", System.getenv("PATH"));
        return path == null ? "" : path;
    }

    /**
     * How a check is started: {@code /bin/sh -c} on Unix. Checks are written for a POSIX shell, so on Windows they run
     * in Git for Windows' bash (a coding task needs git anyway), else in {@code cmd /c}.
     */
    static List<String> shellCommand(String command, boolean windows, java.util.Optional<Path> gitBash) {
        if (!windows) {
            return List.of("/bin/sh", "-c", command);
        }
        return gitBash.map(b -> List.of(b.toString(), "-c", command)).orElseGet(() -> List.of("cmd.exe", "/c", command));
    }

    /**
     * Git for Windows' bash, found from git.exe on {@code path} ({@code <root>\cmd\git.exe} or {@code <root>\bin\git.exe},
     * bash at {@code <root>\bin\bash.exe}). Looking for "bash" on the PATH instead would usually find
     * {@code C:\Windows\System32\bash.exe}, which starts WSL, not a shell on this machine's files.
     */
    static java.util.Optional<Path> gitBash(String path) {
        for (String entry : path.split(java.io.File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            try {
                Path git = Path.of(entry.strip(), "git.exe");
                Path root = git.getParent().getParent();
                if (root != null && java.nio.file.Files.isRegularFile(git)) {
                    Path bash = root.resolve("bin").resolve("bash.exe");
                    if (java.nio.file.Files.isRegularFile(bash)) {
                        return java.util.Optional.of(bash);
                    }
                }
            } catch (java.nio.file.InvalidPathException e) {
                // a malformed PATH entry: skip it
            }
        }
        return java.util.Optional.empty();
    }

    String text(Path dir, String... args) {
        Result r = git(dir, args);
        if (!r.ok()) {
            throw new GitException(String.join(" ", args), r.output());
        }
        return r.out.strip();
    }

    /** Besides the usual allowlist: what builds and git's own transport need to find their tools and keys. */
    private static final String[] BUILD_ENV = {"JAVA_HOME", "MAVEN_HOME", "M2_HOME", "MAVEN_OPTS", "GRADLE_HOME",
            "GRADLE_USER_HOME", "GOPATH", "GOROOT", "GOPROXY", "CARGO_HOME", "RUSTUP_HOME", "PYTHONPATH", "VIRTUAL_ENV",
            "NVM_DIR", "PNPM_HOME", "SSH_AUTH_SOCK", "GIT_SSH_COMMAND"};

    /**
     * {@code killedOnShutdown}: a check (a build, a test run) is ended with the server; git itself is let finish.
     * {@code confined}: run in the sandbox (bound to {@code dir} and, for a worktree, its repository).
     */
    private Result run(List<String> cmd, Path dir, int timeoutSeconds, Map<String, String> extraEnv, boolean killedOnShutdown,
                       boolean confined) {
        long start = System.currentTimeMillis();
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        // Checks run the repository's own build, i.e. code an agent wrote: none of the server's secrets for it.
        com.superagent.core.security.ChildEnvironment.limit(pb, BUILD_ENV);
        pb.environment().putAll(env);
        pb.environment().putAll(extraEnv);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0"); // never hang on a password prompt
        pb.environment().put("GIT_CONFIG_NOSYSTEM", "1"); // the machine's system config isn't the task's
        pb.environment().remove("GIT_EXEC_PATH");
        pb.environment().remove("GIT_EXTERNAL_DIFF");
        if (confined) { // code the agent wrote, or git reading config the agent wrote: only inside the sandbox
            com.superagent.runtime.sandbox.RunSandbox.current().confine(pb, dir);
        }
        try {
            Process p = pb.start();
            if (killedOnShutdown) {
                com.superagent.runtime.cli.CliProcesses.track(p);
            }
            p.getOutputStream().close();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread a = pump(p.getInputStream(), out);
            Thread b = pump(p.getErrorStream(), err);
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                a.join(2000);
                b.join(2000);
                return new Result(124, out.toString(StandardCharsets.UTF_8),
                        err.toString(StandardCharsets.UTF_8) + "\n（超过 " + timeoutSeconds + " 秒，已停止）",
                        System.currentTimeMillis() - start);
            }
            a.join(5000);
            b.join(5000);
            return new Result(p.exitValue(), out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8),
                    System.currentTimeMillis() - start);
        } catch (IOException e) {
            return new Result(127, "", e.getMessage(), System.currentTimeMillis() - start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(130, "", "interrupted", System.currentTimeMillis() - start);
        }
    }

    private static Thread pump(InputStream in, ByteArrayOutputStream sink) {
        Thread t = new Thread(() -> {
            try (in) {
                in.transferTo(sink);
            } catch (IOException ignored) {
                // the process ended
            }
        }, "git-io");
        t.setDaemon(true);
        t.start();
        return t;
    }

    static String tail(String s, int chars) {
        if (s == null) {
            return "";
        }
        String t = s.strip();
        return t.length() <= chars ? t : "…" + t.substring(t.length() - chars);
    }

    /** A git step that had to work (and didn't). */
    static final class GitException extends RuntimeException {
        GitException(String what, String output) {
            super("git " + what + " 失败：" + tail(output, 800));
        }
    }
}
