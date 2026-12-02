package com.superagent.plugin.api;

/**
 * A perspective an independent review can take, each in a conversation of its own ({@code reviewers: [editor]} in a
 * work type): {@code perspective} what it looks at and what counts as not met; {@code seesNotes}: it gets the author's
 * notes and evidence; {@code readsRepo}: it may look into the repository (read only).
 */
public record Reviewer(String name, String label, String perspective, boolean seesNotes, boolean readsRepo) {
}
