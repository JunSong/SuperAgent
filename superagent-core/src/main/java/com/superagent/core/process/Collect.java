package com.superagent.core.process;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Lines to bring back from a CLI's own state when its process ends, read on the machine that ran it: in the files under
 * {@code root} matching {@code glob} that changed while it ran, the lines matching {@code match}, the last {@code tail}
 * of each. A CLI that tells only there what a run did (Codex: each request's context, its compactions) is read so,
 * without the control plane reaching into that machine's disk. Read-only; capped.
 *
 * @param env  the variable naming the root in the run's environment (CODEX_HOME)
 * @param home the root when that variable isn't set: a directory under the home of the user the run runs as (.codex)
 */
public record Collect(String env, String home, String glob, String match, int tail) {

    public static final int MAX_TAIL = 200;
    public static final int MAX_FILES = 20;
    public static final int MAX_LINE = 64 * 1024;

    public Collect {
        if (glob == null || glob.isBlank() || glob.startsWith("/") || List.of(glob.split("/")).contains("..")) {
            throw new IllegalArgumentException("a glob under the CLI's own directory: " + glob);
        }
        if (home == null || home.isBlank() || home.startsWith("/") || home.contains("..")) {
            throw new IllegalArgumentException("a directory under the user's home: " + home);
        }
        Pattern.compile(match);
        tail = Math.max(1, Math.min(MAX_TAIL, tail));
    }

    /** What one file gave: its path under the root, and the lines kept. */
    public record Collected(String file, List<String> lines) {
        public Collected {
            lines = List.copyOf(lines);
        }
    }
}
