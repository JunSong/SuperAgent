package com.superagent.runtime.process;

import com.superagent.core.process.ProcessLauncher;
import com.superagent.runtime.cli.CliPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static org.assertj.core.api.Assertions.assertThat;

/** Routing put in front of the launcher stays there whichever Spring makes first: it or the CLI-aware local one. */
@Isolated // the process-wide launcher
class ProcessesTest {

    @Test
    void routingInstalledBeforeTheLocalLauncherIsMadeStaysInFront() {
        ProcessLauncher routing = spec -> {
            throw new UnsupportedOperationException("routing");
        };
        try {
            Processes.use(routing);
            new Processes(new CliPaths("/tmp/sa-processes-test-node")); // Spring makes the bean after the routing
            assertThat(Processes.launcher()).isSameAs(routing);
            assertThat(Processes.local()).isInstanceOf(LocalProcessLauncher.class).isNotSameAs(routing);
        } finally {
            Processes.use(Processes.local());
        }
        assertThat(Processes.launcher()).isSameAs(Processes.local());
    }
}
