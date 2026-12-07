package com.superagent.runtime.process;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.process.ProcessLauncher;
import com.superagent.core.security.ChildEnvironment;
import com.superagent.runtime.cli.CliPaths;
import com.superagent.runtime.cli.CliProcesses;
import com.superagent.runtime.sandbox.RunSandbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Starts processes on this machine: the environment allowlist ({@link ChildEnvironment}), the CLIs' search path
 * ({@link CliPaths}), the sandbox ({@link RunSandbox}) and the shutdown registry ({@link CliProcesses}), in that order —
 * what every caller used to do itself.
 */
public class LocalProcessLauncher implements ProcessLauncher {

    private final CliPaths cliPaths; // null: nothing to add to the search path

    public LocalProcessLauncher(CliPaths cliPaths) {
        this.cliPaths = cliPaths;
    }

    @Override
    public LaunchedProcess launch(LaunchSpec spec) throws IOException {
        return new Local(build(spec).start(), spec.tracked());
    }

    /** The process builder as it will start; package-visible for tests. */
    ProcessBuilder build(LaunchSpec spec) {
        ProcessBuilder pb = new ProcessBuilder(new java.util.ArrayList<>(spec.argv())); // CliPaths rewrites argv[0]
        if (spec.workdir() != null) {
            pb.directory(spec.workdir().toFile());
        }
        if (!spec.inheritEnv()) {
            ChildEnvironment.limit(pb, spec.keepEnv().toArray(String[]::new));
        }
        if (spec.findCli() && cliPaths != null) {
            cliPaths.apply(pb);
        }
        pb.environment().putAll(spec.env());
        spec.unsetEnv().forEach(pb.environment()::remove);
        switch (spec.stderr()) {
            case MERGE -> pb.redirectErrorStream(true);
            case DISCARD -> pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            case PIPE -> { }
        }
        if (spec.stdoutFile() != null) {
            pb.redirectOutput(spec.workdir().resolve(spec.stdoutFile()).toFile());
        } else if (spec.stdout() == LaunchSpec.Output.DISCARD) {
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        }
        if (spec.confined() && spec.workdir() != null) {
            RunSandbox.current().confine(pb, spec.workdir(), spec.writable());
        }
        return pb;
    }

    private static final class Local implements LaunchedProcess {
        private final Process process;

        Local(Process process, boolean tracked) {
            this.process = tracked ? CliProcesses.track(process) : process;
        }

        @Override public OutputStream stdin() { return process.getOutputStream(); }
        @Override public InputStream stdout() { return process.getInputStream(); }
        @Override public InputStream stderr() { return process.getErrorStream(); }
        @Override public boolean waitFor(Duration timeout) throws InterruptedException {
            return process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }
        @Override public int waitFor() throws InterruptedException { return process.waitFor(); }
        @Override public int exitCode() { return process.exitValue(); }
        @Override public boolean alive() { return process.isAlive(); }
        @Override public void kill() { CliProcesses.kill(process); }
        @Override public void terminate(Duration grace) throws InterruptedException {
            java.util.List<ProcessHandle> children = process.descendants().toList();
            process.destroy();
            try {
                if (!process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                }
            } finally {
                children.forEach(ProcessHandle::destroyForcibly);
            }
        }
        @Override public long pid() { return process.pid(); }
    }
}
