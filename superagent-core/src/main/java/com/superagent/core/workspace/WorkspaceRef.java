package com.superagent.core.workspace;

/**
 * A workspace, wherever it is: {@code worker} is the machine that holds it ({@value #LOCAL} for this one) and
 * {@code root} its absolute path there. The control plane uses the path only as text (in a prompt, a command line for
 * that machine); its files are reached through {@link WorkspaceFiles}.
 */
public record WorkspaceRef(String worker, String root) {

    public static final String LOCAL = "local";

    public WorkspaceRef {
        if (worker == null || worker.isBlank() || root == null || root.isBlank()) {
            throw new IllegalArgumentException("a workspace needs a worker and a root");
        }
    }

    /** A workspace on this machine; null for no path. */
    public static WorkspaceRef local(String root) {
        return root == null || root.isBlank() ? null : new WorkspaceRef(LOCAL, root);
    }

    /** {@code relative} as a path on the workspace's machine, for a prompt or a command line run there. */
    public String path(String relative) {
        String r = relative == null ? "" : relative.replace('\\', '/').replaceAll("^/+", "");
        return r.isEmpty() ? root : root.replaceAll("[/\\\\]+$", "") + "/" + r;
    }
}
