package com.superagent.core.workspace;

/**
 * A workspace, wherever it is: {@code worker} is the machine that holds it ({@value #LOCAL} for this one) and
 * {@code root} its absolute path there. The control plane uses the path only as text (in a prompt, a command line for
 * that machine); its files are reached through {@link WorkspaceFiles}.
 */
public record WorkspaceRef(String worker, String root) {

    public static final String LOCAL = "local";
    /** The root of a reference to a whole machine rather than one workspace in it. */
    public static final String MACHINE = "*";

    public WorkspaceRef {
        if (worker == null || worker.isBlank() || root == null || root.isBlank()) {
            throw new IllegalArgumentException("a workspace needs a worker and a root");
        }
    }

    /** A workspace on this machine; null for no path. */
    public static WorkspaceRef local(String root) {
        return root == null || root.isBlank() ? null : new WorkspaceRef(LOCAL, root);
    }

    /**
     * The whole of this machine: for the platform's own look at it (where a repository really is, git's own state),
     * by absolute path and with links followed as the operating system does. Never for a path an agent chose.
     */
    public static WorkspaceRef machine() {
        return new WorkspaceRef(LOCAL, MACHINE);
    }

    public boolean isMachine() {
        return MACHINE.equals(root);
    }

    /** {@code relative} as a path on the workspace's machine, for a prompt or a command line run there. */
    public String path(String relative) {
        if (isMachine()) {
            return relative;
        }
        String r = relative == null ? "" : relative.replace('\\', '/').replaceAll("^/+", "");
        return r.isEmpty() ? root : root.replaceAll("[/\\\\]+$", "") + "/" + r;
    }
}
