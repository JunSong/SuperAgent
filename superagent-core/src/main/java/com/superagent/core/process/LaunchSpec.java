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
 *   <li>{@code company}: whose run it is, which decides where its CLI state lives on the machine that runs it
 *       ({@link Placeholders}); null: the company the caller runs in.</li>
 *   <li>{@code files}: written before it starts, removed when it ends ({@link StagedFile}).</li>
 *   <li>{@code worker}: the machine it runs on ({@code local}, or a Worker's id); {@code workdir} is a path there.</li>
 *   <li>{@code companyKey}: it carries one of the company's model credentials (a Key, or a gateway token for one),
 *       which never goes to an employee's own computer (v0.4 §7): the router refuses it there.</li>
 * </ul>
 * The argv, the env values and the staged files' paths may name places on the machine that runs it by
 * {@link Placeholders placeholder}; the launcher there puts in the real paths.
 */
public record LaunchSpec(List<String> argv, Path workdir, Map<String, String> env, List<String> keepEnv,
                         List<String> unsetEnv, boolean inheritEnv, boolean findCli, boolean confined,
                         List<String> writable, Output stdout, String stdoutFile, Output stderr, boolean tracked,
                         Duration timeout, String company, List<StagedFile> files, String worker, List<Collect> collect,
                         String key, boolean companyKey) {

    public LaunchSpec(List<String> argv, Path workdir, Map<String, String> env, List<String> keepEnv,
                      List<String> unsetEnv, boolean inheritEnv, boolean findCli, boolean confined,
                      List<String> writable, Output stdout, String stdoutFile, Output stderr, boolean tracked,
                      Duration timeout, String company, List<StagedFile> files, String worker, List<Collect> collect,
                      String key) {
        this(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout, stdoutFile, stderr,
                tracked, timeout, company, files, worker, collect, key, false);
    }

    public LaunchSpec(List<String> argv, Path workdir, Map<String, String> env, List<String> keepEnv,
                      List<String> unsetEnv, boolean inheritEnv, boolean findCli, boolean confined,
                      List<String> writable, Output stdout, String stdoutFile, Output stderr, boolean tracked,
                      Duration timeout, String company, List<StagedFile> files, String worker) {
        this(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout, stdoutFile, stderr,
                tracked, timeout, company, files, worker, List.of(), null);
    }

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
        files = files == null ? List.of() : List.copyOf(files);
        collect = collect == null ? List.of() : List.copyOf(collect);
        worker = worker == null || worker.isBlank() ? com.superagent.core.workspace.WorkspaceRef.LOCAL : worker;
        if (stdout == Output.MERGE) {
            throw new IllegalArgumentException("only error output can be merged");
        }
    }

    /** {@code argv} in {@code workdir}, both outputs piped, tracked, no timeout. */
    public static LaunchSpec of(List<String> argv, Path workdir) {
        return new LaunchSpec(argv, workdir, Map.of(), List.of(), List.of(), false, false, false, List.of(),
                Output.PIPE, null, Output.PIPE, true, null, null, List.of(), null);
    }

    /** {@code argv} in a workspace, on the machine that holds it. */
    public static LaunchSpec in(com.superagent.core.workspace.WorkspaceRef ws, List<String> argv) {
        return of(argv, Path.of(ws.root())).change(e -> e.worker = ws.worker());
    }

    /** Whether it runs on this machine. */
    public boolean local() {
        return com.superagent.core.workspace.WorkspaceRef.LOCAL.equals(worker);
    }

    /** The fields as they're being changed: every wither below edits one and builds a new spec. */
    private static final class Edit {
        List<String> argv, keepEnv, unsetEnv, writable;
        Path workdir;
        Map<String, String> env;
        boolean inheritEnv, findCli, confined, tracked;
        Output stdout, stderr;
        String stdoutFile, company, worker;
        Duration timeout;
        List<StagedFile> files;
        List<Collect> collect;
        String key;
        boolean companyKey;

        Edit(LaunchSpec s) {
            argv = s.argv; workdir = s.workdir; env = s.env; keepEnv = s.keepEnv; unsetEnv = s.unsetEnv;
            inheritEnv = s.inheritEnv; findCli = s.findCli; confined = s.confined; writable = s.writable;
            stdout = s.stdout; stdoutFile = s.stdoutFile; stderr = s.stderr; tracked = s.tracked; timeout = s.timeout;
            company = s.company; files = s.files; worker = s.worker; collect = s.collect; key = s.key;
            companyKey = s.companyKey;
        }

        LaunchSpec build() {
            return new LaunchSpec(argv, workdir, env, keepEnv, unsetEnv, inheritEnv, findCli, confined, writable, stdout,
                    stdoutFile, stderr, tracked, timeout, company, files, worker, collect, key, companyKey);
        }
    }

    private LaunchSpec change(java.util.function.Consumer<Edit> edit) {
        Edit e = new Edit(this);
        edit.accept(e);
        return e.build();
    }

    public LaunchSpec env(Map<String, String> more) {
        Map<String, String> all = new LinkedHashMap<>(env);
        all.putAll(more);
        return change(e -> e.env = all);
    }

    public LaunchSpec keepEnv(List<String> names) {
        return change(e -> e.keepEnv = names);
    }

    public LaunchSpec unsetEnv(List<String> names) {
        return change(e -> e.unsetEnv = names);
    }

    /** Keeps the server's whole environment: the platform's own installs and probes only. */
    public LaunchSpec inheritEnv(boolean on) {
        return change(e -> e.inheritEnv = on);
    }

    public LaunchSpec findCli(boolean on) {
        return change(e -> e.findCli = on);
    }

    /** Runs it in the sandbox, with {@code writableDirs} writable besides its working directory. */
    public LaunchSpec confined(List<String> writableDirs) {
        return change(e -> {
            e.confined = true;
            e.writable = writableDirs;
        });
    }

    public LaunchSpec stdout(Output how) {
        return change(e -> e.stdout = how);
    }

    /** Standard output to {@code name} under the working directory, not a pipe. */
    public LaunchSpec stdoutFile(String name) {
        return change(e -> e.stdoutFile = name);
    }

    public LaunchSpec stderr(Output how) {
        return change(e -> e.stderr = how);
    }

    public LaunchSpec tracked(boolean on) {
        return change(e -> e.tracked = on);
    }

    public LaunchSpec timeout(Duration limit) {
        return change(e -> e.timeout = limit);
    }

    /** Whose run it is (the company), when not the one the caller runs in. */
    public LaunchSpec company(String id) {
        return change(e -> e.company = id);
    }

    /** Runs it on {@code worker} ({@code local} or a Worker's id). */
    public LaunchSpec on(String worker) {
        return change(e -> e.worker = worker);
    }

    /** Also brings back these lines of the CLI's own state when it ends ({@link LaunchedProcess#collected()}). */
    public LaunchSpec collect(Collect what) {
        List<Collect> all = new java.util.ArrayList<>(collect);
        all.add(what);
        return change(e -> e.collect = all);
    }

    /**
     * Runs it under {@code key} on its Worker (a task turn's), not a new id: after a restart of the control plane, a
     * launch with the same key takes the process still running there back, its output replayed from the start, rather
     * than starting another. Null: an ordinary process.
     */
    public LaunchSpec key(String key) {
        return change(e -> e.key = key);
    }

    /** Marks it as carrying a company model credential (or not): see {@code companyKey}. */
    public LaunchSpec companyKey(boolean on) {
        return change(e -> e.companyKey = on);
    }

    /** Also writes {@code file} before it starts (removed when it ends). */
    public LaunchSpec stage(StagedFile file) {
        List<StagedFile> all = new java.util.ArrayList<>(files);
        all.add(file);
        return change(e -> e.files = all);
    }
}
