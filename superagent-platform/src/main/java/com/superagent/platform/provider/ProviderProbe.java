package com.superagent.platform.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.runtime.cli.CliPaths;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Inspects a vendor CLI: whether it is installed, its version, whether it looks authenticated, and (over the network)
 * the latest published version. The checks of a CLI ({@link #find}) run on the machine the company's runs of it use:
 * this server or a Worker; {@link #findBinary} and {@link #version(Path, List)} are this server's own.
 * Commands run as argv through the ProcessLauncher — never through a shell.
 */
@Component
public class ProviderProbe {

    private static final Pattern SEMVER = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)");
    /** A launcher's notice about a newer release (grok prints one to stderr): names that release, not the installed one. */
    private static final Pattern UPDATE_NOTICE = Pattern.compile("(?i)update available");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CliPaths paths;
    private com.superagent.core.worker.CliMachines machines; // null: every check runs here (tests, no Workers)

    public ProviderProbe(CliPaths paths) {
        this.paths = paths;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMachines(com.superagent.core.worker.CliMachines machines) {
        this.machines = machines;
    }

    /** A CLI as the checks run it: here by its path, or on a Worker by its name (that machine finds it). */
    public record Cli(String machine, String command) {
        public boolean local() {
            return com.superagent.core.workspace.WorkspaceRef.LOCAL.equals(machine);
        }
    }

    /**
     * {@code cli} on the machine the company's runs of it use: what a check finds there holds for those runs. Empty:
     * not installed here; a Worker's is only known by running it. No machine that can take it now is
     * {@link ProbeUnreachableException}: the last result stands.
     */
    public Optional<Cli> find(String cli) throws ProbeUnreachableException {
        String machine = machine(cli);
        if (com.superagent.core.workspace.WorkspaceRef.LOCAL.equals(machine)) {
            return findBinary(cli).map(b -> new Cli(machine, b.toString()));
        }
        return Optional.of(new Cli(machine, cli));
    }

    /** As {@link #find} for a check that can't go on without it. */
    public Cli require(String cli) throws ProbeUnreachableException, IOException {
        return find(cli).orElseThrow(() -> new IOException(cli + " is not installed"));
    }

    private String machine(String cli) throws ProbeUnreachableException {
        if (machines == null) {
            return com.superagent.core.workspace.WorkspaceRef.LOCAL;
        }
        return machines.forCli(cli).orElseThrow(() -> new ProbeUnreachableException(
                "没有在线的 Worker 能跑 " + cli + "，等它上线后再检测"));
    }

    /**
     * {@code args} run by {@code cli} on its machine, in a scratch directory of its own there ({@link
     * com.superagent.core.process.Placeholders#RUN}, as are the files a check stages). The platform's own check: the
     * machine's whole environment.
     */
    public com.superagent.core.process.LaunchSpec spec(Cli cli, List<String> args) {
        List<String> argv = new ArrayList<>();
        argv.add(cli.command());
        argv.addAll(args);
        com.superagent.core.process.LaunchSpec s = com.superagent.core.process.LaunchSpec
                .of(argv, Path.of(com.superagent.core.process.Placeholders.RUN)).inheritEnv(true).platform(true).tracked(false);
        return cli.local() ? s.env(java.util.Map.of("PATH", String.join(File.pathSeparator, searchPath())))
                : s.findCli(true).on(cli.machine());
    }

    /** What the status check sees of a CLI on the machine its runs use. */
    public record Installed(boolean installed, String version) {
    }

    /**
     * How long what a Worker said about a CLI (installed, version, signed in) is taken as still true. The status check
     * runs every few seconds; here that reads files, there it would start the CLI over the network each time.
     */
    static final java.time.Duration REMOTE_ANSWER_TTL = java.time.Duration.ofSeconds(60);
    private record Answer(java.time.Instant at, Object value) {
    }
    private final java.util.Map<String, Answer> remoteAnswers = new java.util.concurrent.ConcurrentHashMap<>();

    /** {@code ask}'s answer about a CLI on a Worker, reused while fresh; a Worker's id is its company's alone. */
    @SuppressWarnings("unchecked")
    private <T> T remembered(Cli cli, String what, java.util.function.Supplier<T> ask) {
        String key = cli.machine() + "/" + cli.command() + "/" + what;
        Answer known = remoteAnswers.get(key);
        if (known != null && known.at().plus(REMOTE_ANSWER_TTL).isAfter(java.time.Instant.now())) {
            return (T) known.value();
        }
        T value = ask.get();
        if (value != null) {
            remoteAnswers.put(key, new Answer(java.time.Instant.now(), value));
        }
        return value;
    }

    /** Whether {@code entry}'s CLI is installed where its runs go, and its version; empty: that machine isn't there now. */
    public Optional<Installed> inspect(ProviderCatalog.Entry entry) {
        Optional<Cli> cli;
        try {
            cli = find(entry.cli());
        } catch (ProbeUnreachableException e) {
            return Optional.empty();
        }
        if (cli.isEmpty()) {
            return Optional.of(new Installed(false, null));
        }
        if (cli.get().local()) {
            return Optional.of(new Installed(true, version(Path.of(cli.get().command()), entry).orElse(null)));
        }
        Installed seen = remembered(cli.get(), "installed", () -> inspectThere(cli.get(), entry));
        return Optional.ofNullable(seen);
    }

    /** Runs the CLI's version command on its Worker; null: the Worker went away meanwhile, nothing is known. */
    private Installed inspectThere(Cli cli, ProviderCatalog.Entry entry) {
        try {
            com.superagent.core.process.LaunchedProcess p = com.superagent.runtime.process.Processes.launcher()
                    .launch(spec(cli, entry.versionArgs()).stderr(com.superagent.core.process.LaunchSpec.Output.MERGE));
            if (!p.waitFor(java.time.Duration.ofSeconds(15))) {
                p.kill();
                return new Installed(true, null);
            }
            return new Installed(true, semver(new String(p.stdout().readAllBytes(), StandardCharsets.UTF_8)).orElse(null));
        } catch (IOException e) {
            // Refused there (no such program), unless the Worker went away meanwhile: then nothing is known.
            boolean stillThere;
            try {
                stillThere = cli.machine().equals(machine(entry.cli()));
            } catch (ProbeUnreachableException gone) {
                stillThere = false;
            }
            return stillThere ? new Installed(false, null) : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    public Optional<Path> findBinary(String cli) {
        return paths.find(cli);
    }

    /**
     * An npm CLI's version from its own package.json (the binary is a symlink into the package), so the status
     * check needn't run a CLI that may not support {@code --version}; falls back to running it.
     */
    public Optional<String> version(Path binary, ProviderCatalog.Entry entry) {
        if (entry.npmPackage() != null) {
            Optional<String> fromPackage = packageVersion(binary, entry.npmPackage());
            if (fromPackage.isPresent()) {
                return fromPackage;
            }
        }
        return version(binary, entry.versionArgs());
    }

    static Optional<String> packageVersion(Path binary, String npmPackage) {
        try {
            for (Path dir = binary.toRealPath().getParent(); dir != null; dir = dir.getParent()) {
                Path pkg = dir.resolve("package.json");
                if (Files.isRegularFile(pkg)) {
                    JsonNode json = JSON.readTree(pkg.toFile());
                    if (npmPackage.equals(json.path("name").asText())) {
                        return semver(json.path("version").asText(""));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // not an npm install, or unreadable: fall back to asking the binary
        }
        return Optional.empty();
    }

    /** Runs {@code <binary> <versionArgs>} with a short timeout and extracts a semver; empty if it fails. */
    public Optional<String> version(Path binary, List<String> versionArgs) {
        List<String> cmd = new ArrayList<>();
        cmd.add(binary.toString());
        cmd.addAll(versionArgs);
        try {
            com.superagent.core.process.LaunchedProcess p = com.superagent.runtime.process.Processes.launcher().launch(com.superagent.core.process.LaunchSpec.of(cmd, null).inheritEnv(true).platform(true).tracked(false).stderr(com.superagent.core.process.LaunchSpec.Output.MERGE));
            if (!p.waitFor(java.time.Duration.ofSeconds(8))) {
                p.kill();
                return Optional.empty();
            }
            String out = new String(p.stdout().readAllBytes(), StandardCharsets.UTF_8);
            return semver(out);
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    /** Heuristic auth signal: a known credentials file exists or a known API-key env var is set. */
    public boolean looksAuthenticated(ProviderCatalog.Entry entry) {
        for (String env : entry.authEnvVars()) {
            String v = System.getenv(env);
            if (v != null && !v.isBlank()) {
                return true;
            }
        }
        for (String f : entry.authFiles()) {
            if (Files.isRegularFile(Path.of(expandHome(f)))) {
                return true;
            }
        }
        return false;
    }

    /** Ask Codex itself, so its configured home and OS credential store are handled by the CLI. */
    public boolean codexLoggedIn() throws ProbeUnreachableException {
        return loginStatus("codex", List.of("login", "status"), List.of("CODEX_API_KEY", "OPENAI_API_KEY"));
    }

    /** Claude Code's own subscription login ({@code claude login}): {@code claude auth status} exits 0 when signed in. */
    public boolean claudeLoggedIn() throws ProbeUnreachableException {
        return loginStatus("claude", List.of("auth", "status"), List.of("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"));
    }

    /** Doubao's account login ({@code doubao login} scans a QR): {@code doubao auth status} exits 0 when signed in. */
    public boolean doubaoLoggedIn() throws ProbeUnreachableException {
        return loginStatus("doubao", List.of("auth", "status"), List.of());
    }

    /**
     * Runs the CLI's login check without its key variables, so only the CLI's own login counts. No machine to run it
     * on (the Workers still connecting after a start) is not "not signed in": {@link ProbeUnreachableException}.
     */
    private boolean loginStatus(String cli, List<String> args, List<String> keyVars) throws ProbeUnreachableException {
        Optional<Cli> found = find(cli);
        if (found.isEmpty()) {
            return false;
        }
        // Doubao's native runtime updates itself on a cold start, so even `auth status` can outlast the 8s
        // the quick CLIs need.
        long wait = "doubao".equals(cli) ? 45 : 8;
        return found.get().local() ? signedIn(found.get(), args, keyVars, wait)
                : remembered(found.get(), "login " + String.join(" ", args), () -> signedIn(found.get(), args, keyVars, wait));
    }

    private boolean signedIn(Cli cli, List<String> args, List<String> keyVars, long waitSeconds) {
        try {
            com.superagent.core.process.LaunchedProcess process = com.superagent.runtime.process.Processes.launcher().launch(spec(cli, args)
                    .stdout(com.superagent.core.process.LaunchSpec.Output.DISCARD).stderr(com.superagent.core.process.LaunchSpec.Output.DISCARD)
                    .unsetEnv(List.copyOf(keyVars)));
            if (!process.waitFor(java.time.Duration.ofSeconds(waitSeconds))) {
                process.kill();
                return false;
            }
            return process.exitCode() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The search path for CLIs (PATH, then common global-install dirs). */
    List<String> searchPath() {
        return paths.searchPath();
    }

    static Optional<String> semver(String text) {
        if (text == null) {
            return Optional.empty();
        }
        for (String line : text.split("\\R")) {
            if (UPDATE_NOTICE.matcher(line).find()) {
                continue;
            }
            Matcher m = SEMVER.matcher(line);
            if (m.find()) {
                return Optional.of(m.group(0));
            }
        }
        return Optional.empty();
    }

    private static String expandHome(String p) {
        return p.startsWith("~/") ? System.getProperty("user.home") + p.substring(1) : p;
    }
}
