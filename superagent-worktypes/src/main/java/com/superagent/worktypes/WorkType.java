package com.superagent.worktypes;

import java.util.List;

/**
 * A way of doing one kind of work: its steps, the standards each step follows, how each counts as done, and what the
 * whole is checked against at the end. Kept as a skill whose text opens with a {@code worktype:} block (see
 * {@link WorkTypes}); {@code guide} is the text after the block, one {@code ## 〈step name〉} section per step;
 * {@code content} the whole text (a task keeps it, so a later change doesn't alter a run under way).
 *
 * @param space      {@code personal} or {@code company}
 * @param acceptance what the delivered work is checked against, one line each
 * @param deliverables the file types it must hand over ({@code md}, {@code png}…); empty: a reply is enough
 */
public record WorkType(String id, String name, String description, String space, boolean builtIn, boolean enabled,
                       boolean canWrite, String deliverable, List<String> deliverables, List<String> acceptance,
                       List<Step> steps, String guide, String content, Repo repo) {

    /** Whether the work reads a code repository: {@code REQUIRED} (the task must name one), {@code OPTIONAL}, or {@code NONE}. */
    public enum Repo { NONE, OPTIONAL, REQUIRED }

    /** The platform checks a written document can opt into (the writing flow's checks, by their names). */
    public static final java.util.Set<String> CHECKS = java.util.Set.of("code_refs", "evidence_ids", "numbers", "mermaid",
            "concreteness", "banned_phrases", "links", "wechat");
    /** The perspectives a review can take, each in a conversation of its own. */
    public static final java.util.Set<String> REVIEWERS = java.util.Set.of("editor", "architect", "fact_checker", "verifier",
            "reader", "implementer");

    /** What a step does; the platform knows how to run each. */
    public enum Action {
        /** The agent puts together what the user should agree to, and the task waits until they do. */
        CONFIRM,
        /** The agent does a part of the work in the task's conversation. */
        WORK,
        /** The agent writes the deliverable; the platform checks it (sections, word list, files) and sends it back to fix. */
        WRITE,
        /** Another model, in a new conversation, checks the delivered work against the acceptance list. */
        REVIEW,
        /** The work is handed over. */
        DELIVER
    }

    /**
     * {@code sections}: headings the written document must have, each a list of accepted names (a heading containing
     * any of them counts); {@code checks}: the platform checks the document opts into (WRITE); {@code evidence}: the step
     * keeps an evidence log the later checks read (WORK); {@code reviewers}: the perspectives of the review (REVIEW).
     */
    public record Step(String key, String name, Action action, List<String> standards, String done, List<List<String>> sections,
                       List<String> checks, boolean evidence, List<String> reviewers) {
    }

    /** The {@code ## 〈step name〉} section of the guide, or "" when there is none. */
    public String guideFor(Step step) {
        return WorkTypes.section(guide, step.name());
    }

    /** The guide's opening section ({@code ## 这类工作是什么}), what the whole work is about. */
    public String overview() {
        return WorkTypes.section(guide, WorkTypes.OVERVIEW);
    }
}
