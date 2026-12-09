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
        if (!spec.local()) {
            throw new IOException("a run for Worker " + spec.worker() + ", not this machine: not started");
        }
        String company = spec.company();
        if (company == null || company.equals(com.superagent.core.tenant.TenantContext.current().orElse(null))) {
            return launchHere(spec);
        }
        try {
            return com.superagent.core.tenant.TenantContext.callChecked(company, () -> launchHere(spec));
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /** Stages its files, makes its placeholders real, starts it; what was staged goes when it ends. */
    private LaunchedProcess launchHere(LaunchSpec spec) throws IOException {
        Staging staging = new Staging(spec.workdir());
        try {
            for (com.superagent.core.process.StagedFile f : spec.files()) {
                staging.write(f);
            }
            LaunchSpec real = resolved(spec, staging);
            if (real.workdir() != null) {
                java.nio.file.Files.createDirectories(real.workdir()); // a run's workspace is made where it runs (v0.4 §6)
            }
            ProcessBuilder pb = build(real);
            java.util.function.Supplier<java.util.List<com.superagent.core.process.Collect.Collected>> collected =
                    collector(real, pb.environment());
            Runnable stop = real.confined() && real.workdir() != null
                    ? RunSandbox.current().confine(pb, real.workdir(), real.writable()) : () -> { };
            Process process = pb.start();
            // Waiting for it waits for this too: a process started next with the same staged paths (a conversation's
            // CLI started again) must not lose its files to the cleanup of the one before.
            java.util.concurrent.CompletableFuture<Void> ended = process.onExit().handle((p, e) -> {
                staging.close();
                return null;
            });
            return new Local(process, spec.tracked(), stop, collected, ended);
        } catch (IOException | RuntimeException e) {
            staging.close();
            throw e;
        }
    }

    /** The spec with its placeholders made paths here; an env variable naming a config the company doesn't have is left out. */
    static LaunchSpec resolved(LaunchSpec s, Staging staging) throws IOException {
        java.util.List<String> argv = new java.util.ArrayList<>();
        for (String a : s.argv()) {
            String real = staging.resolve(a);
            if (real == null) {
                throw new IllegalArgumentException("the command names a CLI config this company doesn't have of its own: " + a);
            }
            argv.add(real);
        }
        java.util.Map<String, String> env = new java.util.LinkedHashMap<>();
        for (var e : s.env().entrySet()) {
            String real = staging.resolve(e.getValue());
            if (real != null) {
                env.put(e.getKey(), real);
            }
        }
        // A run with no workspace of its own (a model check) works in ${run}.
        String dir = s.workdir() == null ? null : staging.resolve(s.workdir().toString());
        if (s.workdir() != null && dir == null) {
            throw new IllegalArgumentException("not a working directory: " + s.workdir());
        }
        java.nio.file.Path workdir = dir == null ? null : java.nio.file.Path.of(dir);
        return new LaunchSpec(argv, workdir, env, s.keepEnv(), s.unsetEnv(), s.inheritEnv(), s.findCli(), s.confined(),
                s.writable(), s.stdout(), s.stdoutFile(), s.stderr(), s.tracked(), s.timeout(), s.company(), java.util.List.of(),
                s.worker(), s.collect(), s.key(), s.companyKey());
    }

    /** What the spec's collect finds once it has ended, read in the run's own environment; asked for at most once. */
    private static java.util.function.Supplier<java.util.List<com.superagent.core.process.Collect.Collected>> collector(
            LaunchSpec spec, java.util.Map<String, String> env) {
        if (spec.collect().isEmpty()) {
            return java.util.List::of;
        }
        java.time.Instant since = java.time.Instant.now().minusSeconds(2); // file times are coarse on some disks
        java.util.Map<com.superagent.core.process.Collect, java.nio.file.Path> roots = new java.util.LinkedHashMap<>();
        spec.collect().forEach(c -> roots.put(c, Collector.root(c, env)));
        return new java.util.function.Supplier<>() {
            private java.util.List<com.superagent.core.process.Collect.Collected> found;

            @Override
            public synchronized java.util.List<com.superagent.core.process.Collect.Collected> get() {
                if (found == null) {
                    java.util.List<com.superagent.core.process.Collect.Collected> all = new java.util.ArrayList<>();
                    roots.forEach((c, root) -> all.addAll(Collector.collect(c, root, since)));
                    found = java.util.List.copyOf(all);
                }
                return found;
            }
        };
    }

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

    /** The process builder as it will start, before the sandbox wraps it; package-visible for tests. */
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
        if (WINDOWS) {
            pb.command(WindowsArgs.quote(pb.command())); // the program as it will start: after CliPaths
        }
        pb.environment().putAll(spec.env());
        spec.unsetEnv().forEach(pb.environment()::remove);
        com.superagent.runtime.cli.CodexLeanProcess.configureLeanProcess(pb);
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
        return pb;
    }

    private static final class Local implements LaunchedProcess {
        private final Process process;
        private final Runnable stop; // its container, which outlives a killed docker client
        private final java.util.function.Supplier<java.util.List<com.superagent.core.process.Collect.Collected>> collected;

        private final java.util.concurrent.CompletableFuture<Void> ended; // it exited and its staged files are gone

        Local(Process process, boolean tracked, Runnable stop,
              java.util.function.Supplier<java.util.List<com.superagent.core.process.Collect.Collected>> collected,
              java.util.concurrent.CompletableFuture<Void> ended) {
            this.process = tracked ? CliProcesses.track(process) : process;
            this.stop = stop;
            this.collected = collected;
            this.ended = ended;
        }

        @Override
        public java.util.List<com.superagent.core.process.Collect.Collected> collected() {
            return process.isAlive() ? java.util.List.of() : collected.get();
        }

        @Override public OutputStream stdin() { return process.getOutputStream(); }
        @Override public InputStream stdout() { return process.getInputStream(); }
        @Override public InputStream stderr() { return process.getErrorStream(); }
        @Override public boolean waitFor(Duration timeout) throws InterruptedException {
            try {
                ended.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                return true;
            } catch (java.util.concurrent.TimeoutException e) {
                return false;
            } catch (java.util.concurrent.ExecutionException e) {
                return true; // handle() never fails; the process has ended either way
            }
        }
        @Override public int waitFor() throws InterruptedException {
            waitFor(Duration.ofDays(3650));
            return process.exitValue();
        }
        @Override public int exitCode() { return process.exitValue(); }
        @Override public boolean alive() { return process.isAlive(); }
        @Override public void kill() {
            CliProcesses.kill(process);
            stop.run();
        }
        @Override public void terminate(Duration grace) throws InterruptedException {
            java.util.List<ProcessHandle> children = process.descendants().toList();
            process.destroy();
            try {
                if (!process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                }
            } finally {
                children.forEach(ProcessHandle::destroyForcibly);
                stop.run();
            }
        }
        @Override public long pid() { return process.pid(); }
    }
}
