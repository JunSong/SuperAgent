package com.superagent.core.requirement;

import java.time.Instant;
import java.util.List;

/**
 * Something a project wants done: what (title, description) and whether it's done (status). The description says what
 * done looks like; there is no separate spec or acceptance list. {@code key} is how people and agents refer to it in
 * its project: the built-in source's number ("12", shown as #12), or an external tool's own key ("PAY-123").
 * {@code id} is the built-in row's id (null for an external one). {@code tags} are filled in by the service.
 */
public record Requirement(
        String id,
        String projectId,
        String source,
        String key,
        String title,
        String description,
        RequirementStatus status,
        NeedsYou needsYou,
        String needsNote,
        RequirementPriority priority,
        boolean approved,
        RequirementOrigin origin,
        String owner,
        String createdBy,
        String externalUrl,
        List<String> tags,
        Instant createdAt,
        Instant updatedAt) {

    public Requirement {
        tags = tags == null ? List.of() : List.copyOf(tags);
        priority = priority == null ? RequirementPriority.NORMAL : priority;
    }

    /** The project-wide reference other tables key on: {@code <source>:<key>}. */
    public String ref() {
        return ref(source, key);
    }

    public static String ref(String source, String key) {
        return source + ":" + key;
    }

    /** How it is written in chat and on the board: #12 for the built-in source, the external key otherwise. */
    public String label() {
        return RequirementSource.BUILTIN.equals(source) ? "#" + key : key;
    }

    public Requirement withStatus(RequirementStatus next) {
        return new Requirement(id, projectId, source, key, title, description, next, next == RequirementStatus.DONE
                || next == RequirementStatus.PARKED ? null : needsYou, next == RequirementStatus.DONE
                || next == RequirementStatus.PARKED ? null : needsNote, priority, approved, origin, owner, createdBy,
                externalUrl, tags, createdAt, Instant.now());
    }

    public Requirement withNeeds(NeedsYou needs, String note) {
        return new Requirement(id, projectId, source, key, title, description, status, needs, needs == null ? null : note,
                priority, approved, origin, owner, createdBy, externalUrl, tags, createdAt, Instant.now());
    }

    public Requirement approve() {
        return new Requirement(id, projectId, source, key, title, description, status,
                needsYou == NeedsYou.APPROVE ? null : needsYou, needsYou == NeedsYou.APPROVE ? null : needsNote,
                priority, true, origin, owner, createdBy, externalUrl, tags, createdAt, Instant.now());
    }

    public Requirement withContent(String newTitle, String newDescription, RequirementPriority newPriority) {
        return new Requirement(id, projectId, source, key, newTitle, newDescription, status, needsYou, needsNote,
                newPriority, approved, origin, owner, createdBy, externalUrl, tags, createdAt, Instant.now());
    }

    public Requirement withTags(List<String> newTags) {
        return new Requirement(id, projectId, source, key, title, description, status, needsYou, needsNote, priority,
                approved, origin, owner, createdBy, externalUrl, newTags, createdAt, updatedAt);
    }
}
