package com.superagent.runtime.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The run's view made with Docker: a container per run, from an empty image this Worker builds itself
 * ({@code FROM scratch}, nothing pulled), with only the run's mounts: the programs are this machine's own, as under
 * bubblewrap. On top it has what a container gives: no capabilities, no new privileges, a process limit, the Worker's
 * user. Secrets in the environment reach it by name only ({@code -e NAME}), never on the command line.
 *
 * <p>The container has no network (12-06 §6.3). What it reaches are the Worker's own services — model gateway, file
 * MCP, the egress proxy, the only way out — at the very addresses the run was given: a {@link RunRelay} started first
 * in the container listens on those loopback ports and carries each connection over a Unix socket to the Worker's
 * {@link PortBridge}. That needs no route between the container and the Worker (Docker Desktop's "host" network is its
 * VM's, not this machine's), only a shared file.
 */
final class DockerSandbox implements Sandbox {

    private static final Logger log = LoggerFactory.getLogger(DockerSandbox.class);

    static final String IMAGE = "superagent-run:1";
    /** Where the Worker's sandbox directory (its bridge socket, the relay's class) is in a container. */
    static final String INSIDE = "/run/superagent";
    static final String OWNER = "org.superagent.sandbox.owner";
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final String docker;
    private final Path dir; // the Worker's sandbox directory: <data-dir>/sandbox
    private final String owner;
    private final String user;
    private final Map<String, String> client; // what the docker client itself needs: its config, its daemon
    private volatile Egress egress;
    private PortBridge bridge;

    DockerSandbox(String docker, Path dataDir, String user, Map<String, String> client) {
        this.docker = docker;
        this.dir = dataDir.toAbsolutePath().normalize().resolve("sandbox");
        this.owner = dataDir.toAbsolutePath().normalize().toString();
        this.user = user;
        this.client = client;
    }

    /** Docker as found here, its image made, and what this Worker left running last time removed. */
    static DockerSandbox start(Path dataDir) {
        String docker = onPath("docker");
        if (docker == null || run(List.of(docker, "version", "--format", "{{.Server.Version}}"), null, 30) != 0) {
            throw new IllegalStateException("--sandbox docker, but Docker isn't usable here: install it, start its "
                    + "daemon, and let this Worker's user use it");
        }
        if (run(List.of(docker, "image", "inspect", IMAGE), null, 30) != 0
                && run(List.of(docker, "build", "-q", "-t", IMAGE, "-"),
                "FROM scratch\nLABEL org.superagent.sandbox=1\n", 120) != 0) {
            throw new IllegalStateException("--sandbox docker, but its empty image " + IMAGE + " couldn't be built");
        }
        DockerSandbox box = new DockerSandbox(docker, dataDir, user(), client());
        box.removeLeftovers();
        return box;
    }

    @Override
    public String isolation() {
        return "docker";
    }

    /** The bridge opened and the relay's class put where containers find it. */
    @Override
    public synchronized void egress(Egress egress) {
        try {
            Path classFile = dir.resolve("classes").resolve(RunRelay.class.getName().replace('.', '/') + ".class");
            Files.createDirectories(classFile.getParent());
            try (var in = RunRelay.class.getResourceAsStream(RunRelay.class.getSimpleName() + ".class")) {
                if (in == null) {
                    throw new IOException("the relay's class isn't on the classpath");
                }
                Files.write(classFile, in.readAllBytes());
            }
            if (bridge != null) {
                bridge.close();
            }
            bridge = PortBridge.start(dir.resolve("bridge.sock"), egress.ports());
            this.egress = egress;
        } catch (IOException e) {
            throw new IllegalStateException("--sandbox docker, but its runs' bridge couldn't open in " + dir
                    + " (a Unix socket path is at most 107 bytes): " + e.getMessage(), e);
        }
    }

    @Override
    public Runnable confine(ProcessBuilder pb, Path workdir, List<String> writable) {
        Egress e = egress;
        if (e != null) {
            Sandbox.proxyEnv(pb.environment(), e);
        }
        String name = "superagent-run-" + UUID.randomUUID();
        pb.command(command(name, pb.command(), pb.environment(), workdir, writable, e));
        pb.environment().putAll(client);
        return () -> run(List.of(docker, "rm", "-f", name), null, 30);
    }

    List<String> command(String name, List<String> cmd, Map<String, String> env, Path workdir, List<String> writable,
                         Egress egress) {
        RunView view = RunView.of(cmd, env, workdir, writable);
        List<RunView.Mount> extra = new ArrayList<>();
        Path java = Path.of(System.getProperty("java.home"));
        if (egress != null) {
            extra.add(new RunView.Mount(dir, Path.of(INSIDE), false));
            extra.add(new RunView.Mount(java, java, false));
        }
        List<String> args = new ArrayList<>(List.of(docker, "run", "--rm", "-i", "--init", "--name", name,
                "--label", OWNER + "=" + owner, "--user", user, "--network", "none",
                "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "4096",
                "--tmpfs", "/tmp", "-e", "TMPDIR=/tmp", "-w", view.workdir.toString()));
        for (RunView.Mount m : mounts(view, extra)) {
            args.addAll(List.of("-v", m.source() + ":" + m.target() + (m.writable() ? "" : ":ro")));
        }
        env.keySet().stream().sorted()
                .filter(k -> NAME.matcher(k).matches() && !k.startsWith("DOCKER_") && !k.equals("TMPDIR"))
                .forEach(k -> args.addAll(List.of("-e", k)));
        args.add(IMAGE);
        if (egress != null) {
            args.addAll(List.of(java.resolve("bin/java").toString(), "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                    "-Xmx32m", "-XX:-UsePerfData", "-XX:+DisplayVMOutputToStderr", "-cp", INSIDE + "/classes",
                    RunRelay.class.getName(), INSIDE + "/bridge.sock",
                    String.join(",", egress.ports().stream().sorted().map(String::valueOf).toList()), "--"));
        }
        args.addAll(cmd);
        return args;
    }

    /**
     * The view's mounts as Docker takes them: one per target (the later wins, as under bubblewrap), only what's there
     * (Docker would make a missing source as root), none with a {@code :} or {@code ,} it would misread. Not
     * {@code /sbin}: {@code --init} puts its reaper there (on most systems it's only a link to {@code /usr/sbin}).
     */
    private static List<RunView.Mount> mounts(RunView view, List<RunView.Mount> extra) {
        Map<Path, RunView.Mount> byTarget = new LinkedHashMap<>();
        List<RunView.Mount> all = new ArrayList<>(view.mounts);
        all.addAll(extra);
        for (RunView.Mount m : all) {
            String s = m.source().toString(), t = m.target().toString();
            if (Files.exists(m.source()) && !t.equals("/sbin") && !s.contains(":") && !s.contains(",") && !t.contains(":") && !t.contains(",")) {
                byTarget.remove(m.target());
                byTarget.put(m.target(), m);
            }
        }
        return List.copyOf(byTarget.values());
    }

    /** Containers of this Worker that outlived it (it was killed, so the clients that would have removed them were). */
    private void removeLeftovers() {
        try {
            Process p = new ProcessBuilder(docker, "ps", "-aq", "--filter", "label=" + OWNER + "=" + owner)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            List<String> ids = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip).filter(s -> !s.isEmpty()).toList();
            p.waitFor(30, TimeUnit.SECONDS);
            if (!ids.isEmpty()) {
                List<String> rm = new ArrayList<>(List.of(docker, "rm", "-f"));
                rm.addAll(ids);
                run(rm, null, 60);
                log.info("Removed {} run container(s) left from this Worker's last start", ids.size());
            }
        } catch (IOException e) {
            log.warn("Couldn't list this Worker's leftover run containers: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The Worker's own user and group: what the run writes in its workspace stays the Worker's. */
    private static String user() {
        try {
            Path self = Path.of("/proc/self");
            return Files.getAttribute(self, "unix:uid") + ":" + Files.getAttribute(self, "unix:gid");
        } catch (IOException | UnsupportedOperationException e) {
            throw new IllegalStateException("--sandbox docker needs a Unix user to run as", e);
        }
    }

    /** The docker client's own setup, kept whatever HOME the run is given. */
    private static Map<String, String> client() {
        Map<String, String> c = new LinkedHashMap<>();
        for (String k : List.of("DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_CONFIG", "DOCKER_CERT_PATH", "DOCKER_TLS_VERIFY")) {
            String v = System.getenv(k);
            if (v != null) {
                c.put(k, v);
            }
        }
        Path config = Path.of(System.getProperty("user.home"), ".docker");
        if (!c.containsKey("DOCKER_CONFIG") && Files.isDirectory(config)) {
            c.put("DOCKER_CONFIG", config.toString());
        }
        return Map.copyOf(c);
    }

    private static String onPath(String program) {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            Path p = Path.of(dir.isEmpty() ? "." : dir, program);
            if (Files.isExecutable(p)) {
                return p.toAbsolutePath().toString();
            }
        }
        return null;
    }

    /** Runs a docker command to its end; its exit code, or -1 when it couldn't run or took too long. */
    private static int run(List<String> cmd, String stdin, int seconds) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try (var in = p.getOutputStream()) {
                if (stdin != null) {
                    in.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            }
            if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return -1;
            }
            return p.exitValue();
        } catch (IOException e) {
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }
}
