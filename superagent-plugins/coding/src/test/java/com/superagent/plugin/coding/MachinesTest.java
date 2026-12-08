package com.superagent.plugin.coding;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** A coding task on an employee's Windows computer, run from a control plane that may be Linux. */
class MachinesTest {

    @Test
    void aWindowsRepositoryOnAWorkerIsAbsoluteAndKeptInForwardSlashes() {
        assertThat(Machines.absolute("C:\\work\\code\\calc")).isTrue();
        assertThat(Machines.absolute("c:/work/code/calc")).isTrue();
        assertThat(Machines.absolute("/home/ada/calc")).isTrue();
        assertThat(Machines.absolute("work/calc")).isFalse();

        Path repo = Machines.on("w1", "C:\\work\\code\\calc");
        assertThat(repo.toString()).isEqualTo("worker:w1:C:/work/code/calc");
        assertThat(Machines.abs(repo)).isEqualTo("C:/work/code/calc");
        assertThat(Machines.windows(repo)).isTrue();
        assertThat(Machines.windows(Machines.on("w1", "/home/ada/calc"))).isFalse();
    }

    /** git on Windows prints C:/…; Java's real path there is C:\…: both stay on that Worker, neither is relative. */
    @Test
    void pathsGitAndTheWorkerPrintOnWindowsStayOnThatMachine() {
        Path dir = Machines.on("w1", "C:/work/code/calc");
        assertThat(Machines.there(dir, "C:/work/code/calc\n").toString()).isEqualTo("worker:w1:C:/work/code/calc");
        assertThat(Machines.there(dir, "C:\\work\\code\\calc").toString()).isEqualTo("worker:w1:C:/work/code/calc");
        assertThat(Machines.there(dir, ".git").toString()).isEqualTo("worker:w1:C:/work/code/calc/.git");

        // Parents and relative paths split on the slashes, as on the machine itself.
        Path common = Machines.there(dir, "C:/work/code/calc/.git");
        assertThat(common.getParent().toString()).isEqualTo("worker:w1:C:/work/code/calc");
        assertThat(common.getParent().relativize(Machines.there(dir, "C:/work/code/calc/.git/info/exclude")).toString())
                .isEqualTo(".git/info/exclude");
    }
}
