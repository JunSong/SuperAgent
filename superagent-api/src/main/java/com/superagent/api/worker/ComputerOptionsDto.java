package com.superagent.api.worker;

/**
 * Its owner's choices for their own computer: {@code idleOnly}, take work only while it's idle (no keyboard or mouse use
 * for a while, on mains power); {@code maxRuns}, at most this many at once (null: as many as it says it can);
 * {@code reviewModel}, the model a review there runs on (null: one picked unlike the work's). {@code models}: those its
 * CLIs' accounts may use, as it reported them (shown, not saved).
 */
public record ComputerOptionsDto(boolean idleOnly, Integer maxRuns, String reviewModel, java.util.List<String> models) {

    public ComputerOptionsDto(boolean idleOnly, Integer maxRuns) {
        this(idleOnly, maxRuns, null, java.util.List.of());
    }
}
