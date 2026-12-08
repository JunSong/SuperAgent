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

    private static volatile ProcessLauncher local = new LocalProcessLauncher(null);
    private static volatile ProcessLauncher launcher = local;
    /** Routing was put in front: it stays there whichever bean Spring makes first. */
    private static volatile boolean routed;

    @Autowired
    Processes(CliPaths cliPaths) {
        local = new LocalProcessLauncher(cliPaths);
        if (!routed) {
            launcher = local;
        }
    }

    /** Where every process goes: this machine's launcher, or one that sends a Worker's runs there. */
    public static ProcessLauncher launcher() {
        return launcher;
    }

    /** This machine's own launcher. */
    public static ProcessLauncher local() {
        return local;
    }

    /** Puts {@code routing} in front (it sends this machine's runs to {@link #local()}); {@code local()} itself takes it out. */
    public static void use(ProcessLauncher routing) {
        launcher = routing;
        routed = routing != local;
    }
}
