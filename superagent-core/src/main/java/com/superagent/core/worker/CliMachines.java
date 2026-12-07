package com.superagent.core.worker;

import java.util.Optional;

/**
 * The machine a CLI run with no workspace of its own goes to (a model check, a login check): the one the current
 * company's runs of that CLI would use, so what it finds holds for them.
 */
public interface CliMachines {

    /**
     * {@link com.superagent.core.workspace.WorkspaceRef#LOCAL this server} or a Worker's id; empty when only Workers
     * may be used and none that can run {@code cli} is connected now.
     */
    Optional<String> forCli(String cli);

    /**
     * Where a run of {@code cli} with no workspace of its own (a memory summary, file tags, a quick question) makes one
     * for itself: a directory on the machine {@link #forCli} picks, as text naming it (this server's: its temp
     * directory). Empty as for {@link #forCli}.
     */
    Optional<String> scratchRoot(String cli);

    /**
     * Where a run with no workspace of its own goes when it's done for someone (v0.4 §5): {@code root} as for
     * {@link #scratchRoot}; {@code ownComputerOf} the employee whose own computer it is (null: not one), and then
     * {@code clis} the CLIs found there. A run there uses the account its CLI is signed in to, never the company's Key.
     */
    record Scratchspace(String root, String ownComputerOf, java.util.List<String> clis) {
        public Scratchspace {
            clis = clis == null ? java.util.List.of() : java.util.List.copyOf(clis);
        }

        public boolean ownComputer() {
            return ownComputerOf != null;
        }
    }

    /**
     * Where a run of {@code cli} with no workspace of its own goes when it's done for {@code user}'s work with agent
     * {@code agentId} (null: none in particular): where their runs of it go. Their own computer when they run it
     * there, or when no other machine can take a run of {@code cli} now; else as {@link #scratchRoot}.
     */
    default Optional<Scratchspace> scratchFor(String user, String agentId, String cli) {
        return scratchRoot(cli).map(root -> new Scratchspace(root, null, java.util.List.of()));
    }

    /**
     * Whether a Worker reported {@code program} (ffmpeg, node, npx) among those it found; false for one not connected.
     * This server's own programs are not answered here.
     */
    default boolean hasProgram(String worker, String program) {
        return false;
    }
}
