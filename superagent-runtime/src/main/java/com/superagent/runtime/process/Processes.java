package com.superagent.runtime.process;

import com.superagent.core.process.ProcessLauncher;
import com.superagent.runtime.cli.CliPaths;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The launcher every process goes through. Static like {@code RunSandbox.current()}: runners are built in many ways
 * (and without Spring in tests), and a server has one launcher. Spring sets the configured one at startup.
 */
@Component
public class Processes {

    private static volatile ProcessLauncher launcher = new LocalProcessLauncher(null);

    @Autowired
    Processes(CliPaths cliPaths) {
        launcher = new LocalProcessLauncher(cliPaths);
    }

    public static ProcessLauncher launcher() {
        return launcher;
    }
}
