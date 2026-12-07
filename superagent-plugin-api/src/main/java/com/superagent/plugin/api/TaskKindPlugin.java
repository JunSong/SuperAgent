package com.superagent.plugin.api;

/**
 * One kind of task, as a plugin brings it (superagent-plugins/*): how a chat offers it (its name, when to choose it, the rows of
 * its confirm table, the tools the chat needs for it), the settings the company's admins tune, and the script that
 * draws its part of the task page. How it runs is its sub-interface's: {@link TaskHarness} (fixed steps) or
 * {@link SubtaskKind} (split into subtasks, then summed up).
 */
public interface TaskKindPlugin {

    /** The task kind it runs (its storage name, e.g. {@code coding}). */
    String kind();

    // --- how a chat offers it ---

    /** Its name for people, e.g. 「编码」. */
    default String label() {
        return kind();
    }

    /** When to choose it, for the agent picking a task's kind (one line, in the order special kinds are listed). */
    default String description() {
        return "";
    }

    /**
     * Its confirm table, in place of the general one: Markdown rows {@code | 参数 | 状态 | 内容 |}, the agent's own rows
     * marked {@code %s} (the "who does it" row only some agents have); null keeps the general table.
     */
    default String confirmTable() {
        return null;
    }

    /** What the agent does before listing that table (call a tool to fill a row in…); "" when nothing. */
    default String confirmGuide() {
        return "";
    }

    /** Tools (CLI names, e.g. {@code mcp__superagent__coding_targets}) a chat needs to set one up. */
    default java.util.List<String> chatTools() {
        return java.util.List.of();
    }

    /**
     * Tools (CLI names) a task of this kind gets on its own runs besides the platform's, for handing in what its
     * harness reads (coding: {@code spec_submit}, {@code delivery_submit}). Not on review or check turns.
     */
    default java.util.List<String> taskTools() {
        return java.util.List.of();
    }

    /** Whether a request that names no kind is this one (coding: it names a repository). */
    default boolean claims(TaskParams params) {
        return false;
    }

    /** Whether the company's document standard goes into its turns (false for a flow that writes code). */
    default boolean writesForPeople() {
        return true;
    }

    /** Whether its tasks work on code (a repository, branches): the platform treats their confirmations as the user's own. */
    default boolean codes() {
        return false;
    }

    // --- settings and the page ---

    /** What the company's admins can tune (System settings → Tasks). */
    default java.util.List<SettingSpec> settings() {
        return java.util.List.of();
    }

    /** How the model chooser should think of it, in a few words (e.g. 「要改代码、跑命令、验证」); null: an ordinary task. */
    default String modelHint() {
        return null;
    }

    /** A script (under the classpath's static/) that draws its part of the task page; null when the common view does. */
    default String script() {
        return null;
    }
}
