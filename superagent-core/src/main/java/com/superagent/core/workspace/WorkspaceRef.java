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
        if (worker == null || worker.isBlank() || root == null || root.isBlank() || worker.contains(":")) {
            throw new IllegalArgumentException("a workspace needs a worker and a root");
        }
    }

    /** A workspace on this machine; null for no path. */
    public static WorkspaceRef local(String root) {
        return root == null || root.isBlank() ? null : new WorkspaceRef(LOCAL, root);
    }

    private static final String REMOTE = "worker:";
    private static final java.util.regex.Pattern WINDOWS_ROOT = java.util.regex.Pattern.compile("[A-Za-z]:[/\\\\]");

    /**
     * A workspace from its text as tasks and conversations keep it: a plain path is this machine's;
     * {@code worker:<id>:/path} is that path on that Worker. The text survives being joined and split as a path
     * ({@code Path.of(...).resolve(...)}), and fails loudly where it's taken for a local absolute path. Null for none.
     */
    public static WorkspaceRef of(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        if (!text.startsWith(REMOTE)) {
            return new WorkspaceRef(LOCAL, text);
        }
        int colon = text.indexOf(':', REMOTE.length());
        // A Worker on Windows has drive paths: worker:<id>:C:/Users/… (older ones kept C:\Users\…).
        if (colon < 0 || !(text.startsWith("/", colon + 1) || WINDOWS_ROOT.matcher(text).region(colon + 1, text.length()).lookingAt())) {
            throw new IllegalArgumentException("not a workspace on a Worker: " + text);
        }
        return new WorkspaceRef(text.substring(REMOTE.length(), colon), text.substring(colon + 1));
    }

    /** What {@link #of} reads back. */
    public String text() {
        return isLocal() ? root : REMOTE + worker + ":" + root;
    }

    public boolean isLocal() {
        return LOCAL.equals(worker);
    }

    /**
     * The whole of this machine: for the platform's own look at it (where a repository really is, git's own state),
     * by absolute path and with links followed as the operating system does. Never for a path an agent chose.
     */
    public static WorkspaceRef machine() {
        return machine(LOCAL);
    }

    /** The whole of a Worker's machine, as {@link #machine()} is this one's. */
    public static WorkspaceRef machine(String worker) {
        return new WorkspaceRef(worker, MACHINE);
    }

    public boolean isMachine() {
        return MACHINE.equals(root);
    }

    private static final String CLI_CONFIG = "cli-config:", CLI_SESSION = "cli-session:", CLI_HOME = "cli-home:";
    private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    /**
     * A company's config directory for a CLI on the machine that runs it (the machine's own when the company runs as
     * the operator): for the platform to read what the CLI recorded there (Codex's rollouts). Looked at and read only.
     */
    public static WorkspaceRef cliConfig(String worker, String company, String cli) {
        return new WorkspaceRef(worker, CLI_CONFIG + name(company) + ":" + name(cli));
    }

    /** One conversation's state directory for a CLI there (Kimi's logs): looked at and read only. */
    public static WorkspaceRef cliSession(String worker, String company, String name, String session) {
        return new WorkspaceRef(worker, CLI_SESSION + name(company) + ":" + name(name) + "/" + name(session));
    }

    /** The company's own directory of that name for a CLI there (Codex's home of its own): read only. */
    public static WorkspaceRef cliHome(String worker, String company, String name) {
        return new WorkspaceRef(worker, CLI_HOME + name(company) + ":" + name(name));
    }

    private static String name(String s) {
        if (s == null || !NAME.matcher(s).matches()) {
            throw new IllegalArgumentException("not a company, CLI or conversation id: " + s);
        }
        return s;
    }

    /** A CLI's state directory ({@link #cliConfig}, {@link #cliSession}, {@link #cliHome}): read only. */
    public boolean isCliState() {
        return root.startsWith(CLI_CONFIG) || root.startsWith(CLI_SESSION) || root.startsWith(CLI_HOME);
    }

    /**
     * For a CLI state reference: {@code [company, kind, rest]}: {@code config} and a CLI, {@code session} and
     * {@code name/session}, {@code home} and a name.
     */
    public String[] cliStateParts() {
        if (!isCliState()) {
            throw new IllegalStateException("not a CLI state directory: " + root);
        }
        String prefix = root.startsWith(CLI_CONFIG) ? CLI_CONFIG : root.startsWith(CLI_SESSION) ? CLI_SESSION : CLI_HOME;
        String[] p = root.substring(prefix.length()).split(":", 2);
        return new String[] {p[0], prefix.substring(4, prefix.length() - 1), p[1]};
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
