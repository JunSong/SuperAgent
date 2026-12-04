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

    /**
     * A project's board: its cards, tag vocabulary (most used first), source, and how many agents are at work.
     * {@code sourceState}: builtin / active / needs-review / unbound — what the page should say about the external
     * source; {@code sourceNote}: why the answer is only the last one fetched, if it is; {@code truncated}: the
     * source had more than one page.
     */
    public record Board(String projectId, String source, String sourceLabel, boolean writable, List<Card> cards,
                        List<TagCount> tags, int agentsWorking, Capabilities capabilities, String projectName,
                        String sourceState, String sourceNote, boolean truncated) {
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

    /** Which of the requirement source's projects this project corresponds to (the source is one per company). */
    public record Binding(String externalProject, String externalProjectLabel) {
    }

    /** One of the external tool's projects, for a project owner to choose. */
    public record ExternalOption(String key, String name) {
    }

    /**
     * The company's external requirement source as the administrator's page shows it. {@code state}: builtin (not
     * configured), draft, active, needs-review; {@code mappingJson}: the mapping as stored or being edited.
     */
    public record AdminSource(String sourceKey, String connectorId, String connectorName, String state,
                              String mappingJson, String confirmedBy, Instant confirmedAt, Instant updatedAt) {
    }

    /** What an administrator saves while editing; nothing takes effect until confirm. */
    public record SourceDraft(String connectorId, String mappingJson) {
    }

    /** {@code mappingJson}: what the model proposed; {@code excluded}: tools left out because they delete. */
    public record Discovered(String mappingJson, List<String> excluded, List<String> warnings, int tools) {
    }

    public record Trial(String connectorId, String mappingJson, String externalProject) {
    }

    public record TrialItem(String key, String title, String status, String priority, String externalStatus) {
    }

    public record TrialResult(List<TrialItem> items, List<String> warnings) {
    }
}
