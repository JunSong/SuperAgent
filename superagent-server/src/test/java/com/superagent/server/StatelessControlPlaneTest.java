package com.superagent.server;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v0.4 W2: the control plane reads and writes no workspace. Files reach a run only through its Worker's file MCP, and
 * what the platform needs back is handed in; the workspace layer ({@code Workspaces}) is the Worker's own. Checked on
 * the sources: outside the Worker and that layer, only the places below still use it, each for the reason given.
 */
class StatelessControlPlaneTest {

    private static final Path ROOT = Path.of("").toAbsolutePath().getParent();
    private static final Pattern WORKSPACE_IO = Pattern.compile("\\bWorkspaces\\.(files|local)\\(\\)");

    /** The Worker itself, the workspace layer, and the protocol's two ends of it. */
    private static final List<String> THE_LAYER = List.of(
            "superagent-worker/", "superagent-worker-tck/", "superagent-worker-remote/",
            "superagent-runtime/src/main/java/com/superagent/runtime/workspace/");

    /** Still here, and why; each goes when its stage does. */
    private static final Map<String, String> UNTIL_LATER = Map.of(
            "superagent-plugins/coding/", "stage 5: a coding task's checkout, merge and checks (v0.4 §8)",
            "superagent-plugins/writing/src/main/java/com/superagent/plugin/writing/TechChecks.java",
            "stage 5: reads the code repository a technical article cites",
            "superagent-task/src/main/java/com/superagent/task/harness/worktype/WorkTypeHarness.java",
            "stage 5: where the repository a work type reads really is, looked at on the machine that holds it",
            "superagent-media/src/main/java/com/superagent/media/",
            "cutting audio with ffmpeg in the company's scratch on a Worker: the platform's own run, no agent's workspace",
            "superagent-runtime/src/main/java/com/superagent/runtime/cli/KimiCliAgentRunner.java",
            "Kimi's usage, which its output lacks, read from its own session cache (its home), not a workspace");

    @Test
    void theControlPlaneReadsAndWritesNoWorkspace() throws IOException {
        List<String> found = new ArrayList<>();
        List<String> used = new ArrayList<>();
        try (Stream<Path> all = Files.walk(ROOT)) {
            for (Path file : all.filter(p -> p.toString().endsWith(".java") && p.toString().contains("/src/main/java/")
                    && !p.toString().contains("/target/")).toList()) {
                String rel = ROOT.relativize(file).toString().replace('\\', '/');
                if (!rel.startsWith("superagent-") || THE_LAYER.stream().anyMatch(rel::startsWith)
                        || !WORKSPACE_IO.matcher(Files.readString(file)).find()) {
                    continue;
                }
                UNTIL_LATER.keySet().stream().filter(rel::startsWith).findFirst().ifPresentOrElse(used::add, () -> found.add(rel));
            }
        }
        assertThat(found).as("workspace reads and writes on the control plane").isEmpty();
        assertThat(used).as("an exception no longer needed: take it off the list").containsAll(UNTIL_LATER.keySet());
    }
}
