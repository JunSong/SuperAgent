package com.superagent.api.worktype;

import java.util.List;

/**
 * A work type as the Work types page shows it: what it is for, its steps (what each does, which standards it follows,
 * how it counts as done) and what the result is checked against. {@code error}: its text has a mistake (then the steps
 * may be empty); {@code content}: the whole text.
 */
public record WorkTypeDto(String id, String name, String description, String space, boolean builtIn, boolean enabled,
                          boolean canWrite, String overview, String deliverable, List<String> acceptance, List<Step> steps,
                          String error, String content,
                          /** none | optional | required: whether the work reads a code repository. */
                          String repo) {

    /**
     * {@code action}: confirm | work | write | review | deliver; {@code guide}: how it is done, for the model;
     * {@code sections}: required headings, alternatives joined with " / "; {@code checks}: the platform checks a written
     * document runs; {@code evidence}: the step keeps an evidence log; {@code reviewers}: the review's perspectives.
     */
    public record Step(String key, String name, String action, String done, List<String> standards, List<String> sections,
                       String guide, List<String> checks, boolean evidence, List<String> reviewers) {
    }
}
