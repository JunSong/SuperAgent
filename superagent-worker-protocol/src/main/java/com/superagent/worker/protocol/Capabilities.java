package com.superagent.worker.protocol;

/**
 * What a Worker can be asked beyond the basics, as it lists them in its register info ({@code capabilities}, since
 * 1.7). The control plane goes by these, never by the protocol's version.
 */
public final class Capabilities {

    /** A run may work in {@code ${run}}, a scratch directory of its own, removed when it ends (a check of a CLI). */
    public static final String RUN_SCRATCH = "run-scratch";

    /**
     * Since 1.12. It has a file MCP (v0.4 §3, {@code file_pull} / {@code file_push}) and puts its address for a run in
     * place of {@code ${files-mcp}} in the run's argv, env values and staged files' content.
     */
    public static final String FILES_MCP = "files-mcp";

    /**
     * Since 1.16. It has the model gateway: puts its address in place of {@code ${model-gateway}} in a run's env values
     * and staged files, and takes the run's model calls there with the company's key, asked for per call.
     */
    public static final String MODEL_GATEWAY = "model-gateway";

    private Capabilities() {
    }
}
