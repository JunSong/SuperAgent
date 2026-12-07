package com.superagent.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;

/** Capacity by memory, and a CLI's version as its --version says it; one that hangs or says nothing has none. */
class MachineReportTest {

    private static final long GB = 1024L * 1024 * 1024;

    @Test
    void itLooksForEveryProvidersProgramByTheNameTheCatalogGivesIt() {
        assertThat(MachineReport.CLIS).contains("qoderclicn", "mcode", "dsh", "git")
                .containsAll(com.superagent.core.provider.ProviderCatalog.all().stream()
                        .map(com.superagent.core.provider.ProviderCatalog.Entry::cli).toList())
                .doesNotHaveDuplicates();
    }

    /** What a review on an employee's own computer may switch to: the models their account lists, nothing on an error. */
    @Test
    void aListedModelIsOneLineUnderTheModelHeading() {
        assertThat(MachineReport.modelsIn("MODEL\nAuto\nQwen4-Max\n  DeepSeek-V4-Pro \nQwen4-Max\n"))
                .containsExactly("Auto", "Qwen4-Max", "DeepSeek-V4-Pro");
        assertThat(MachineReport.modelsIn("Error: not logged in\nRun qoderclicn /login")).isEmpty();
        assertThat(MachineReport.modelsIn("")).isEmpty();
    }

    @Test
    void capacityIsTwoGigabytesARunAfterFourForTheMachineAndAtLeastOne() {
        assertThat(MachineReport.capacity(16 * GB)).isEqualTo(6);
        assertThat(MachineReport.capacity(5 * GB)).isEqualTo(1);
        assertThat(MachineReport.capacity(2 * GB)).isEqualTo(1);
    }

    @Test
    void aHeartbeatCarriesTheMachinesLoadAndTheDiskWhereWorkspacesGoBeforeTheyExist(@TempDir Path tmp) {
        var beat = MachineReport.heartbeat(3, tmp.resolve("not/made/yet").toString());
        assertThat(beat.running()).isEqualTo(3);
        assertThat(beat.memoryTotal()).isPositive();
        assertThat(beat.memoryFree()).isBetween(0L, beat.memoryTotal());
        assertThat(beat.diskTotal()).isPositive();
        assertThat(beat.diskFree()).isBetween(0L, beat.diskTotal());
        assertThat(MachineReport.heartbeat(0, null).diskTotal()).isNull();
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aVersionIsTheFirstDottedNumberItPrints(@TempDir Path tmp) throws Exception {
        assertThat(MachineReport.versionIn("git version 2.43.0\n")).contains("2.43.0");
        assertThat(MachineReport.versionIn("2.1.335 (Claude Code)")).contains("2.1.335");
        assertThat(MachineReport.versionIn("unknown option")).isEmpty();
        assertThat(MachineReport.version(script(tmp, "says", "echo \"codex-cli 0.18.2\""))).contains("0.18.2");
        assertThat(MachineReport.version(script(tmp, "silent", "exit 0"))).isEmpty();
        assertThat(MachineReport.version(tmp.resolve("missing"))).isEmpty();
    }

    private static Path script(Path dir, String name, String body) throws Exception {
        Path p = dir.resolve(name);
        Files.writeString(p, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
        return p;
    }
}
