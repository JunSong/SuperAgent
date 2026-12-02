package com.superagent.core.chat;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * How hard a model thinks before it answers, for the CLIs that let a run say so. Checked against the installed CLIs:
 * Claude Code's {@code --effort} takes low … max; Codex's {@code model_reasoning_effort} low … xhigh. Others take
 * none, so the choice isn't offered for them.
 */
public final class ReasoningEffort {

    public static final List<String> LEVELS = List.of("low", "medium", "high", "xhigh", "max");

    private static final Map<String, List<String>> BY_CLI = Map.of(
            "claude", LEVELS,
            "codex", List.of("low", "medium", "high", "xhigh"));

    private ReasoningEffort() {
    }

    /** Whether {@code cli} accepts {@code level}; false for null (List.of(...).contains(null) would throw). */
    public static boolean accepts(String cli, String level) {
        return level != null && levels(cli).contains(level);
    }

    /** The levels a CLI accepts, weakest first; empty when it takes none. */
    public static List<String> levels(String cli) {
        return cli == null ? List.of() : BY_CLI.getOrDefault(cli.toLowerCase(Locale.ROOT), List.of());
    }

    /** {@code level} if {@code cli} accepts it; null for blank; throws for anything else. */
    public static String check(String cli, String level) {
        if (level == null || level.isBlank()) {
            return null;
        }
        String l = level.strip().toLowerCase(Locale.ROOT);
        if (!levels(cli).contains(l)) {
            throw new IllegalArgumentException("推理强度 " + level + " 不适用于 " + cli
                    + (levels(cli).isEmpty() ? "（它不支持设置推理强度）" : "，可选：" + String.join(" / ", levels(cli))));
        }
        return l;
    }
}
