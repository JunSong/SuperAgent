package com.superagent.core.process;

/**
 * Places on the machine that runs a process, named in a {@link LaunchSpec} (its argv, env values, staged files' paths)
 * so the caller doesn't need to know where they are there. The launcher on that machine puts in the real paths.
 * <ul>
 *   <li>{@code ${run}}: this run's own directory, private to it and removed when it ends; also the working directory
 *       of a run that has no workspace (a model check).</li>
 *   <li>{@code ${cli-config:<cli>}}: the company's own config directory for that CLI (its logins, transcripts). A
 *       company that runs as the operator has none and uses the machine's own: an env variable set to exactly this is
 *       then left out, and anywhere else it's an error.</li>
 *   <li>{@code ${cli-session:<name>/<session>}}: one conversation's own state directory for a CLI.</li>
 *   <li>{@code ${cli-home:<name>}}: the company's own directory of that name for a CLI, even when it runs as the
 *       operator (Codex with a key: a home of its own rather than the operator's ever-growing one).</li>
 *   <li>{@code ${files-mcp}}: the address of the file MCP of the Worker that runs it (v0.4 §3), for this run alone;
 *       filled in by that Worker in the run's argv, env values and staged files' content. Not a path.</li>
 *   <li>{@code ${model-gateway}}: the address of the model gateway of the Worker that runs it (12-06: the gateway is in
 *       the Worker), filled in by that Worker in the run's env values and staged files' content. Not a path.</li>
 * </ul>
 */
public final class Placeholders {

    public static final String RUN = "${run}";
    public static final String FILES_MCP = "${files-mcp}";
    public static final String MODEL_GATEWAY = "${model-gateway}";

    private Placeholders() {
    }

    public static String run(String name) {
        return RUN + "/" + name;
    }

    public static String cliConfig(String cli) {
        return "${cli-config:" + cli + "}";
    }

    public static String cliHome(String name) {
        return "${cli-home:" + name + "}";
    }

    public static String cliSession(String name, String session) {
        return "${cli-session:" + name + "/" + session + "}";
    }
}
