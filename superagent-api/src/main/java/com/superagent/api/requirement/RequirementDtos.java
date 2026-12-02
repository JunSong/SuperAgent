package com.superagent.api.requirement;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** The requirement space as the page and API see it. Status, priority and needs-you are lower-case enum names. */
public final class RequirementDtos {

    private RequirementDtos() {
    }

    /**
     * One card. {@code activity}: what an agent is doing for it now ("正在做：…"), null when nothing runs;
     * {@code needsYou} / {@code needsNote}: why it waits on a person (approve, confirm_done, stuck), null otherwise.
     */
    public record Card(String key, String label, String title, String status, String priority, List<String> tags,
                       String needsYou, String needsNote, String activity, int tasks, int tasksDone, String origin,
                       Instant updatedAt, String projectId, String projectName, boolean writable) {
    }

    /** A project's board: its cards, tag vocabulary (most used first), source, and how many agents are at work. */
    public record Board(String projectId, String source, String sourceLabel, boolean writable, List<Card> cards,
                        List<TagCount> tags, int agentsWorking, Capabilities capabilities, String projectName) {
    }

    public record TagCount(String tag, int count) {
    }

    public record Capabilities(boolean create, boolean edit, boolean approval, boolean autonomous) {
    }

    /** A task done for the requirement. */
    public record TaskRef(String id, String title, String status, BigDecimal spend, Instant updatedAt) {
    }

    /** A line of the progress record. */
    public record Event(String action, String detail, String reason, String taskId, String actor, String actorName,
                        Instant at) {
    }

    public record Detail(Card card, String description, String owner, String ownerName, String createdBy,
                         String externalUrl, List<TaskRef> tasks, BigDecimal spend, List<Event> events,
                         Instant createdAt) {
    }

    /** A new requirement: a title is enough. */
    public record Create(String title, String description, String priority, List<String> tags) {
    }

    /** Only the fields given change; {@code tags} replaces the person-set tags. */
    public record Update(String title, String description, String priority, List<String> tags) {
    }

    /** approve / reject / done / not-done / continue / reopen / park / resume, with an optional note. */
    public record Action(String note) {
    }

    public record Source(String key, String label, boolean available, Capabilities capabilities) {
    }

    public record Binding(String source, String connectorId, String externalProject) {
    }
}
