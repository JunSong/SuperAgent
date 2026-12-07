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
    /** The launcher itself, and the sandbox's check of whether it can run here at all. */
    private static final List<String> ALLOWED = List.of("com/superagent/runtime/process/", "com/superagent/runtime/sandbox/RunSandbox.java");

    @Test
    void onlyTheLauncherStartsProcesses() throws IOException {
        List<String> found = new ArrayList<>();
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> all = Files.walk(ROOT)) {
            all.filter(p -> p.toString().endsWith(".java") && p.toString().contains("/src/main/java/")
                    && ROOT.relativize(p).toString().startsWith("superagent-")).forEach(sources::add);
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
}
