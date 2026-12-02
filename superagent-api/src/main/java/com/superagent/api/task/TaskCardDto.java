package com.superagent.api.task;

import java.time.Instant;

/**
 * How a task stands, as every place that shows it reads it (chats, to-dos, the task page): one task, many windows.
 * {@code mine}: the reader started it, so only they answer it. {@code retrying}: it failed and will be tried again.
 */
public record TaskCardDto(
        String id,
        String title,
        String status,
        boolean retrying,
        /** The step a harness-run task is on, by name; null for the others. */
        String step,
        int progress,
        String createdBy,
        boolean mine,
        Instant updatedAt,
        /** What it waits for its owner to say; null when it doesn't, or the reader isn't its owner. */
        Question question) {

    /** {@code id} changes whenever what is asked does: an answer names the question it answers. */
    public record Question(String id, String text, Instant askedAt) {
    }
}
