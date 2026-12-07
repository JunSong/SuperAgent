package com.superagent.runtime.workspace;

import com.superagent.core.worker.CliMachines;
import com.superagent.core.workspace.WorkspaceRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.UUID;

/**
 * A workspace for one run that has none of its own (a memory summary, file tags, a quick question), made on the
 * machine that run of its CLI goes to and removed when it's closed. Without {@link CliMachines} (no Workers, tests):
 * this server's temp directory.
 */
public final class Scratch implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Scratch.class);

    private final WorkspaceRef parent;
    private final String name;
    private final String cli;
    private final String ownComputerOf;

    private Scratch(WorkspaceRef parent, String name) {
        this(parent, name, null, null);
    }

    private Scratch(WorkspaceRef parent, String name, String cli, String ownComputerOf) {
        this.parent = parent;
        this.name = name;
        this.cli = cli;
        this.ownComputerOf = ownComputerOf;
    }

    /**
     * One for a run of {@code cli} done for {@code user}'s work with agent {@code agentId} (null: none in particular),
     * where their runs of it go ({@link CliMachines#scratchFor}). On their own computer it runs on a CLI there that
     * can use the account it's signed in to ({@code onOwnSignIn}: which can), {@code cli} when it's one: see
     * {@link #cli()} and {@link #ownComputer()}.
     */
    public static Scratch openFor(CliMachines machines, String user, String agentId, String cli, String prefix,
                                  java.util.function.Predicate<String> onOwnSignIn) throws IOException {
        if (machines == null) {
            return open(null, cli, prefix);
        }
        CliMachines.Scratchspace at = machines.scratchFor(user, agentId, cli).orElseThrow(() -> new IOException(
                "没有在线的 Worker 能跑" + (cli == null ? "它" : " " + cli) + "：请启动一台，或打开你电脑上的 Worker"));
        String runs = cli;
        if (at.ownComputer()) {
            runs = cli != null && at.clis().contains(cli) && onOwnSignIn.test(cli) ? cli
                    : at.clis().stream().filter(onOwnSignIn).findFirst().orElseThrow(() -> new IOException(
                            "你电脑上没有能用本机登录账号跑的 CLI（Claude Code、Codex 或 Qoder）"));
        }
        Scratch s = new Scratch(WorkspaceRef.of(at.root()), prefix + UUID.randomUUID(), runs, at.ownComputerOf());
        Workspaces.files().ensure(WorkspaceRef.of(s.workspace()));
        return s;
    }

    /** The CLI to run here: the one asked for, or on someone's own computer one found there (null when not chosen). */
    public String cli() {
        return cli;
    }

    /** Whether it's on an employee's own computer: then the run uses its CLI's own sign-in and default model. */
    public boolean ownComputer() {
        return ownComputerOf != null;
    }

    /** A new one for a run of {@code cli}; {@code prefix} names what it's for. Nowhere to make it: an IOException. */
    public static Scratch open(CliMachines machines, String cli, String prefix) throws IOException {
        String root = machines == null ? System.getProperty("java.io.tmpdir")
                : machines.scratchRoot(cli).orElseThrow(() -> new IOException("没有在线的 Worker 能跑"
                        + (cli == null ? "它" : " " + cli) + "：请启动一台"));
        Scratch s = new Scratch(WorkspaceRef.of(root), prefix + UUID.randomUUID());
        Workspaces.files().ensure(WorkspaceRef.of(s.workspace()));
        return s;
    }

    /** The workspace, as text naming its machine: what a run request takes. */
    public String workspace() {
        return new WorkspaceRef(parent.worker(), parent.path(name)).text();
    }

    /** Removes it; a leftover is harmless (it's logged, not thrown: the run's own outcome is what matters). */
    @Override
    public void close() {
        try {
            Workspaces.files().delete(parent, name);
        } catch (IOException | RuntimeException e) {
            log.debug("scratch {} not removed: {}", workspace(), e.getMessage());
        }
    }
}
