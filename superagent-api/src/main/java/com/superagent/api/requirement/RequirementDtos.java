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
                       Instant updatedAt, String projectId, String projectName, boolean writable, boolean hasPagePrd,
                       int sortOrder, String parentRef, int childCount, int doneChildCount, int needsYouChildren) {

        /** Cards from before ordering existed sort by updatedAt after priority. */
        public Card(String key, String label, String title, String status, String priority, List<String> tags,
                    String needsYou, String needsNote, String activity, int tasks, int tasksDone, String origin,
                    Instant updatedAt, String projectId, String projectName, boolean writable, boolean hasPagePrd) {
            this(key, label, title, status, priority, tags, needsYou, needsNote, activity, tasks, tasksDone, origin,
                    updatedAt, projectId, projectName, writable, hasPagePrd, 0);
        }

        public Card(String key, String label, String title, String status, String priority, List<String> tags,
                    String needsYou, String needsNote, String activity, int tasks, int tasksDone, String origin,
                    Instant updatedAt, String projectId, String projectName, boolean writable, boolean hasPagePrd,
                    int sortOrder) {
            this(key, label, title, status, priority, tags, needsYou, needsNote, activity, tasks, tasksDone, origin,
                    updatedAt, projectId, projectName, writable, hasPagePrd, sortOrder, null, 0, 0, 0);
        }
    }

    /**
     * A project's board: its cards, tag vocabulary (most used first), and how many agents are at work.
     * {@code mode}: builtin, or external when the company keeps its requirements in another platform;
     * {@code connectorName}: that platform's connector, for the page to say where requirements live.
     */
    public record Board(String projectId, boolean writable, List<Card> cards, List<TagCount> tags, int agentsWorking,
                        String projectName, String mode, String connectorName) {
    }

    public record TagCount(String tag, int count) {
    }

    /** A task done for the requirement. */
    public record TaskRef(String id, String title, String status, BigDecimal spend, Instant updatedAt) {
    }

    /** A line of the progress record. */
    public record Event(String action, String detail, String reason, String taskId, String actor, String actorName,
                        Instant at) {
    }

    public record Detail(Card card, String description, String pagePrd, String owner, String ownerName, String createdBy,
                         String externalUrl, List<TaskRef> tasks, BigDecimal spend, List<Event> events,
                         Instant createdAt, ScopeProposal scopeProposal, String parentRef, String parentLabel,
                         String parentTitle, List<Child> children) {

        public Detail {
            children = children == null ? List.of() : List.copyOf(children);
        }

        /** The shape before parent/child requirements, so older callers and tests keep compiling. */
        public Detail(Card card, String description, String pagePrd, String owner, String ownerName, String createdBy,
                      String externalUrl, List<TaskRef> tasks, BigDecimal spend, List<Event> events,
                      Instant createdAt, ScopeProposal scopeProposal) {
            this(card, description, pagePrd, owner, ownerName, createdBy, externalUrl, tasks, spend, events,
                    createdAt, scopeProposal, null, null, null, List.of());
        }

        /** The shape before scope-change proposals, so older callers and tests keep compiling. */
        public Detail(Card card, String description, String pagePrd, String owner, String ownerName, String createdBy,
                      String externalUrl, List<TaskRef> tasks, BigDecimal spend, List<Event> events,
                      Instant createdAt) {
            this(card, description, pagePrd, owner, ownerName, createdBy, externalUrl, tasks, spend, events,
                    createdAt, null, null, null, null, List.of());
        }
    }

    /** One child of a parent requirement, shown on the parent's detail page. */
    public record Child(String key, String label, String title, String status, String priority, String needsYou,
                        String needsNote, int tasks, int tasksDone, boolean writable) {
    }

    /** A proposed change of the requirement's scope, waiting for its owner to accept or keep the current one. */
    public record ScopeProposal(String title, String description, String reason, Instant createdAt) {
    }

    /** A new requirement: a title is enough. {@code parentRef}: put it under this parent, or null for top level. */
    public record Create(String title, String description, String pagePrd, String priority, List<String> tags,
                         String parentRef) {

        public Create(String title, String description, String pagePrd, String priority, List<String> tags) {
            this(title, description, pagePrd, priority, tags, null);
        }
    }

    /**
     * Only the fields given change; {@code tags} replaces the person-set tags.
     * {@code parentRef}: null keeps the current parent, empty moves it to top level, non-empty sets/re-parents it.
     */
    public record Update(String title, String description, String pagePrd, String priority, List<String> tags,
                         Integer sortOrder, String parentRef) {

        public Update(String title, String description, String pagePrd, String priority, List<String> tags,
                      Integer sortOrder) {
            this(title, description, pagePrd, priority, tags, sortOrder, null);
        }

        public Update(String title, String description, String pagePrd, String priority, List<String> tags) {
            this(title, description, pagePrd, priority, tags, null, null);
        }
    }

    /** approve / reject / done / not-done / continue / reopen / park / resume, with an optional note. */
    public record Action(String note) {
    }

}
