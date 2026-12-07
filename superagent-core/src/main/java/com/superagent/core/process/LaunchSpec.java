package com.superagent.core.process;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What to run and how.
 * <ul>
 *   <li>{@code env}: only what this run adds (a key, a token). The base is an allowlist the launcher applies, widened by
 *       {@code keepEnv} and narrowed by {@code unsetEnv}; {@code inheritEnv} keeps the whole environment instead, for the
 *       platform's own installs and probes only, never for anything a user's run controls.</li>
 *   <li>{@code findCli}: put the places vendor CLIs are installed on the search path.</li>
 *   <li>{@code confined}: run in the sandbox, bound to {@code workdir} and {@code writable}.</li>
 *   <li>{@code stdoutFile}: write standard output to this file under {@code workdir} instead of a pipe.</li>
 *   <li>{@code tracked}: ended with the server when it shuts down.</li>
 *   <li>{@code timeout}: for the record and remote launchers; local callers still wait themselves.</li>
 * </ul>
 */
public record LaunchSpec(List<String> argv, Path workdir, Map<String, String> env, List<String> keepEnv,
                         List<String> unsetEnv, boolean inheritEnv, boolean findCli, boolean confined,
                         List<String> writable, Output stdout, String stdoutFile, Output stderr, boolean tracked,
                         Duration timeout) {

    /** What becomes of an output stream: a pipe the caller reads, thrown away, or (error output only) merged into stdout. */
    public enum Output { PIPE, DISCARD, MERGE }

    public LaunchSpec {
        argv = List.copyOf(argv);
        env = env == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(env));
        keepEnv = keepEnv == null ? List.of() : List.copyOf(keepEnv);
        unsetEnv = unsetEnv == null ? List.of() : List.copyOf(unsetEnv);
        writable = writable == null ? List.of() : List.copyOf(writable);
        stdout = stdout == null ? Output.PIPE : stdout;
        stderr = stderr == null ? Output.PIPE : stderr;
        if (stdout == Output.MERGE) {
            throw new IllegalArgumentException("only error output can be merged");
        }
    }

    /** A tracked, unconfined process in {@code workdir} with the base environment, both outputs piped. */
    public static LaunchSpec of(List<String> argv, Path workdir) {
        return new LaunchSpec(argv, workdir, Map.of(), List.of(), List.of(), false, false, false, List.of(),
                Output.PIPE, null, Output.PIPE, true, null);
    }

    public LaunchSpec env(Map<String, String> more) {
        Map<String, String> all = new LinkedHashMap<>(env);
        all.putAll(more);
        return new LaunchSpec(argv, workdir, all, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout,
                stdoutFile, stderr, tracked, timeout);
    }

    public LaunchSpec keepEnv(List<String> names) {
        return new LaunchSpec(argv, workdir, env, names, unsetEnv, inheritEnv, findCli, confined, writable, stdout,
                stdoutFile, stderr, tracked, timeout);
    }

    public LaunchSpec unsetEnv(List<String> names) {
        return new LaunchSpec(argv, workdir, env, keepEnv, names, inheritEnv, findCli, confined, writable, stdout,
                stdoutFile, stderr, tracked, timeout);
    }

    /** Keeps the server's whole environment: the platform's own installs and probes only. */
    public LaunchSpec inheritEnv(boolean on) {
        return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, on, findCli, confined, writable, stdout,
                stdoutFile, stderr, tracked, timeout);
    }

    public LaunchSpec findCli(boolean on) {
        return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, on, confined, writable, stdout,
                stdoutFile, stderr, tracked, timeout);
    }

    /** Runs it in the sandbox, with {@code writableDirs} writable besides its working directory. */
    public LaunchSpec confined(List<String> writableDirs) {
        return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, true, writableDirs, stdout,
                stdoutFile, stderr, tracked, timeout);
    }

    public LaunchSpec stdout(Output how) {
        return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, how,
                stdoutFile, stderr, tracked, timeout);
    }

    /** Standard output to {@code name} under the working directory, not a pipe. */
    public LaunchSpec stdoutFile(String name) {
        return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout,
                name, stderr, tracked, timeout);
    }

    public LaunchSpec stderr(Output how) {
        return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout,
                stdoutFile, how, tracked, timeout);
    }

    public LaunchSpec tracked(boolean on) {
        return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout,
                stdoutFile, stderr, on, timeout);
    }

    public LaunchSpec timeout(Duration limit) {
        return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout,
                stdoutFile, stderr, tracked, limit);
    }
}
