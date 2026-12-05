package com.superagent.runtime.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The command rewrite must work on a command built from List.of(): a kept ACP CLI starts its argv that way. */
class CliPathsApplyTest {

    @Test
    void rewritesAnImmutableCommandInsteadOfThrowing(@TempDir Path dir) throws Exception {
        Path cli = dir.resolve("kimi");
        Files.writeString(cli, "#!/bin/sh\n");
        cli.toFile().setExecutable(true);
        CliPaths paths = new CliPaths(dir.resolve("node").toString());

        ProcessBuilder pb = new ProcessBuilder(List.of(cli.toString(), "acp"));
        paths.apply(pb);

        assertThat(pb.command()).containsExactly(cli.toAbsolutePath().toString(), "acp");
    }
}
