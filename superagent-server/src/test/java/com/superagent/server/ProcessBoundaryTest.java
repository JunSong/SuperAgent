package com.superagent.server;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every process is started through the launcher (com.superagent.runtime.process): that is where its environment, the
 * sandbox and shutdown are handled, and what a Worker takes over. Checked on the sources, so a new call site can't slip
 * past it.
 */
class ProcessBoundaryTest {

    private static final Path ROOT = Path.of("").toAbsolutePath().getParent();
    private static final Pattern STARTS_A_PROCESS = Pattern.compile("new ProcessBuilder\\(|Runtime\\.getRuntime\\(\\)\\.exec\\(");
    /** The launcher itself, the sandbox (its checks, its containers, a run's relay inside one), and the embedded Worker. */
    private static final java.util.regex.Pattern MODULE_SOURCE =
            java.util.regex.Pattern.compile("^superagent-[^/]+/([^/]+/)?src/main/java/");
    private static final List<String> ALLOWED = List.of("com/superagent/runtime/process/", "com/superagent/runtime/sandbox/",
            "com/superagent/worker/hub/EmbeddedWorker.java");

    @Test
    void onlyTheLauncherStartsProcesses() throws IOException {
        List<String> found = new ArrayList<>();
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> all = Files.walk(ROOT)) {
            // A module's own sources only (superagent-x/src, superagent-plugins/x/src): not the copies of a repository a
            // coding task checks out under the server's data directory.
            all.filter(p -> p.toString().endsWith(".java") && MODULE_SOURCE.matcher(
                    ROOT.relativize(p).toString().replace('\\', '/')).find()).forEach(sources::add);
        }
        assertThat(sources).as("main sources found").hasSizeGreaterThan(100);
        for (Path f : sources) {
            String path = f.toString().replace('\\', '/');
            if (ALLOWED.stream().anyMatch(path::contains)) {
                continue;
            }
            List<String> lines = Files.readAllLines(f);
            for (int i = 0; i < lines.size(); i++) {
                if (STARTS_A_PROCESS.matcher(lines.get(i)).find()) {
                    found.add(ROOT.relativize(f) + ":" + (i + 1));
                }
            }
        }
        assertThat(found).as("processes started outside the launcher").isEmpty();
    }

    /**
     * The control plane runs nothing and touches no workspace on its own machine (v0.4 §2): this machine's launcher
     * and workspace files are the Worker's, so outside it (and the runtime layer that defines them) nothing reaches
     * them, and every call goes through the routing to a Worker.
     */
    @Test
    void onlyTheWorkerUsesThisMachinesLauncherAndWorkspaces() throws IOException {
        Pattern local = Pattern.compile("Processes\\.local\\(|Workspaces\\.local\\(|new LocalProcessLauncher\\(|new LocalWorkspaceFiles\\(");
        List<String> found = new ArrayList<>();
        try (Stream<Path> all = Files.walk(ROOT)) {
            for (Path f : all.filter(p -> p.toString().endsWith(".java")).toList()) {
                String rel = ROOT.relativize(f).toString().replace('\\', '/');
                if (!MODULE_SOURCE.matcher(rel).find() || rel.startsWith("superagent-worker/")
                        || rel.startsWith("superagent-runtime/")) {
                    continue;
                }
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    if (local.matcher(lines.get(i)).find()) {
                        found.add(rel + ":" + (i + 1));
                    }
                }
            }
        }
        assertThat(found).as("this machine's launcher or workspaces used outside the Worker").isEmpty();
    }

    /**
     * A runner says what a run needs (its argv, env, the files it stages, by placeholder) and reads back through
     * WorkspaceFiles; it never touches this machine's disk itself, since the run may be on another.
     */
    @Test
    void runnersLeaveTheirMachineToTheLauncher() throws IOException {
        Pattern direct = Pattern.compile("\\bFiles\\.[a-zA-Z]+\\(|CliHomes\\.(tempFile|companyConfig|companyDir|session)\\(");
        Path cli = ROOT.resolve("superagent-runtime/src/main/java/com/superagent/runtime/cli");
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.list(cli)) {
            for (Path f : files.filter(p -> p.getFileName().toString().matches(".*(Runner|WarmSessions|Rollouts)\\.java")).toList()) {
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    if (direct.matcher(lines.get(i)).find()) {
                        found.add(ROOT.relativize(f) + ":" + (i + 1));
                    }
                }
            }
        }
        assertThat(found).as("a runner touching its machine's disk").isEmpty();
    }
}
